//! Vertex AI access for Talk: access tokens from a service account key, the Live endpoint and
//! model names, and one Live session for the Settings test.
//!
//! Why a service account. Vertex AI has no ephemeral tokens (Google's google-genai SDK refuses
//! `auth_tokens.create` for Vertex AI: "only supported in the Gemini Developer client"), and a
//! Vertex AI API key does not expire, so the server must not give a key to the watch. The
//! server keeps the key and gives the watch an OAuth 2 access token, which Google makes for one
//! hour. Give the account only the "Vertex AI User" role (`roles/aiplatform.user`), so a token
//! that leaks from a watch can do no more than call Vertex AI until it expires.
//!
//! Google's protocol, as its docs and SDK give it (read 2026-12-03):
//!
//! - The token: the "JWT bearer" grant (RFC 7523) at the key's `token_uri`, with a JWT signed
//!   RS256 by the key's `private_key`, `iss` the key's `client_email`, and the `cloud-platform`
//!   scope (developers.google.com/identity/protocols/oauth2/service-account).
//! - The Live endpoint: `wss://<host>/ws/google.cloud.aiplatform.v1beta1.LlmBidiService/
//!   BidiGenerateContent`, with `Authorization: Bearer <token>`. The host is
//!   `<location>-aiplatform.googleapis.com`, `aiplatform.<us|eu>.rep.googleapis.com` for a
//!   multi-region, and `aiplatform.googleapis.com` for `global` (`google/genai/_api_client.py`
//!   and `live.py`, version 3.7.0, which also defaults Vertex AI to `v1beta1`).
//! - The model: `projects/<project>/locations/<location>/publishers/google/models/<id>`.

use std::time::Duration;

use axum::http::StatusCode;
use base64::Engine;
use base64::engine::general_purpose::{STANDARD, URL_SAFE_NO_PAD};
use futures::{SinkExt, StreamExt};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use tokio_tungstenite::tungstenite::{self, Message, client::IntoClientRequest};
use wire::ServiceAccountKey;

type HttpError = (StatusCode, String);

/// The scope Vertex AI takes. There is no narrower one: the account's role is what limits it.
const SCOPE: &str = "https://www.googleapis.com/auth/cloud-platform";
/// Where a key without `token_uri` gets its tokens.
const DEFAULT_TOKEN_URI: &str = "https://oauth2.googleapis.com/token";
/// The JWT's lifetime: Google's maximum, which the token then gets too.
const ASSERTION_LIFETIME_SECS: i64 = 3600;
/// The token request's limit. The phone relay gives up on the whole session request after
/// 15 s, and the session read and the briefs run beside it.
const TOKEN_TIMEOUT: Duration = Duration::from_secs(7);
/// A token handed out has at least this long left. The watch moves to a new one 5 minutes
/// before the old one expires, so each token serves a call for 10 minutes or more.
const MIN_TOKEN_LEFT_SECS: i64 = 15 * 60;
/// The Live API version Google's SDK uses for Vertex AI.
const API_VERSION: &str = "v1beta1";
/// The longest Google error line passed on.
const ERROR_LINE_MAX: usize = 300;

/// An access token and when it expires (Unix seconds).
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct AccessToken {
    pub token: String,
    pub expires_at: i64,
}

/// The newest token, with the hash of the key it was made from.
static CACHE: tokio::sync::Mutex<Option<(String, AccessToken)>> =
    tokio::sync::Mutex::const_new(None);

/// The Live endpoint's host for a location, or why the location cannot be one.
pub(crate) fn host(location: &str) -> Result<String, String> {
    let ok = !location.is_empty()
        && location
            .chars()
            .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == '-');
    if !ok {
        return Err(format!(
            "'{location}' is not a Vertex AI location, such as us-central1"
        ));
    }
    Ok(match location {
        "global" => "aiplatform.googleapis.com".to_string(),
        "us" | "eu" => format!("aiplatform.{location}.rep.googleapis.com"),
        _ => format!("{location}-aiplatform.googleapis.com"),
    })
}

/// The Live WebSocket URL for a host from [`host`].
pub(crate) fn ws_url(host: &str) -> String {
    format!(
        "wss://{host}/ws/google.cloud.aiplatform.{API_VERSION}.LlmBidiService/BidiGenerateContent"
    )
}

/// The full model name the setup message takes.
pub(crate) fn model_name(project: &str, location: &str, id: &str) -> String {
    format!("projects/{project}/locations/{location}/publishers/google/models/{id}")
}

/// The key's PKCS #8 DER out of its PEM text.
fn pkcs8_der(pem: &str) -> Result<Vec<u8>, String> {
    let body: String = pem
        .lines()
        .map(str::trim)
        .filter(|l| !l.starts_with("-----"))
        .collect();
    STANDARD
        .decode(body)
        .map_err(|_| "the service account's private_key is not PEM text".to_string())
}

/// The signed JWT that the token endpoint takes for `key`, made at `now` (Unix seconds).
pub(crate) fn jwt_assertion(key: &ServiceAccountKey, now: i64) -> Result<String, String> {
    let der = pkcs8_der(&key.private_key)?;
    let pair = ring::signature::RsaKeyPair::from_pkcs8(&der).map_err(|_| {
        "the service account's private_key is not an RSA key of 2048 to 4096 bits".to_string()
    })?;
    let mut header = json!({ "alg": "RS256", "typ": "JWT" });
    if !key.private_key_id.is_empty() {
        header["kid"] = json!(key.private_key_id);
    }
    let claims = json!({
        "iss": key.client_email,
        "scope": SCOPE,
        "aud": token_uri(key),
        "iat": now,
        "exp": now + ASSERTION_LIFETIME_SECS,
    });
    let signing_input = format!(
        "{}.{}",
        URL_SAFE_NO_PAD.encode(header.to_string()),
        URL_SAFE_NO_PAD.encode(claims.to_string())
    );
    let mut sig = vec![0; pair.public().modulus_len()];
    pair.sign(
        &ring::signature::RSA_PKCS1_SHA256,
        &ring::rand::SystemRandom::new(),
        signing_input.as_bytes(),
        &mut sig,
    )
    .map_err(|_| "could not sign with the service account's private_key".to_string())?;
    Ok(format!("{signing_input}.{}", URL_SAFE_NO_PAD.encode(sig)))
}

fn token_uri(key: &ServiceAccountKey) -> &str {
    let u = key.token_uri.trim();
    if u.is_empty() { DEFAULT_TOKEN_URI } else { u }
}

/// A token for `key` with at least 15 minutes left: the cached one, else a new one.
pub(crate) async fn access_token(
    http: &reqwest::Client,
    key: &ServiceAccountKey,
) -> Result<AccessToken, HttpError> {
    let id = key_hash(key);
    let mut cache = CACHE.lock().await;
    let now = crate::voice::now_secs();
    if let Some((cached_id, t)) = cache.as_ref()
        && *cached_id == id
        && t.expires_at - now >= MIN_TOKEN_LEFT_SECS
    {
        return Ok(t.clone());
    }
    let t = fetch_token(http, key, token_uri(key), now).await?;
    *cache = Some((id, t.clone()));
    Ok(t)
}

/// A hash of the key, so a changed key never gets the old key's token.
fn key_hash(key: &ServiceAccountKey) -> String {
    let mut h = Sha256::new();
    h.update(key.client_email.as_bytes());
    h.update([0]);
    h.update(key.private_key.as_bytes());
    h.update([0]);
    h.update(token_uri(key).as_bytes());
    format!("{:x}", h.finalize())
}

/// Asks `url` for a new token. 502 with Google's own words when it fails.
pub(crate) async fn fetch_token(
    http: &reqwest::Client,
    key: &ServiceAccountKey,
    url: &str,
    now: i64,
) -> Result<AccessToken, HttpError> {
    let assertion = jwt_assertion(key, now).map_err(|e| (StatusCode::CONFLICT, e))?;
    let resp = http
        .post(url)
        .timeout(TOKEN_TIMEOUT)
        .form(&[
            ("grant_type", "urn:ietf:params:oauth:grant-type:jwt-bearer"),
            ("assertion", assertion.as_str()),
        ])
        .send()
        .await
        .map_err(|e| {
            (
                StatusCode::BAD_GATEWAY,
                format!(
                    "Vertex AI unreachable: no answer from Google's token service: {}",
                    e.without_url()
                ),
            )
        })?;
    let status = resp.status().as_u16();
    let text = resp.text().await.unwrap_or_default();
    token_of(status, &text, now)
}

/// The token out of the token endpoint's answer, or the error to pass on.
pub(crate) fn token_of(status: u16, body: &str, now: i64) -> Result<AccessToken, HttpError> {
    let v: Option<Value> = serde_json::from_str(body).ok();
    if (200..300).contains(&status) {
        let token = v
            .as_ref()
            .and_then(|v| v["access_token"].as_str())
            .filter(|t| !t.is_empty());
        return match token {
            Some(t) => Ok(AccessToken {
                token: t.to_string(),
                expires_at: now
                    + v.as_ref()
                        .and_then(|v| v["expires_in"].as_i64())
                        .unwrap_or(ASSERTION_LIFETIME_SECS),
            }),
            None => Err((
                StatusCode::BAD_GATEWAY,
                "Google answered the token request without a token".to_string(),
            )),
        };
    }
    // The OAuth form is `{"error":"invalid_grant","error_description":"..."}`.
    let message = v
        .as_ref()
        .and_then(|v| {
            let code = v["error"].as_str()?;
            Some(match v["error_description"].as_str() {
                Some(d) if !d.is_empty() => format!("{code}: {d}"),
                _ => code.to_string(),
            })
        })
        .unwrap_or_else(|| first_line(body));
    Err((
        StatusCode::BAD_GATEWAY,
        format!(
            "Google refused the service account ({status}): {}",
            crate::watch::clip(&message, ERROR_LINE_MAX)
        ),
    ))
}

fn first_line(body: &str) -> String {
    body.lines()
        .map(str::trim)
        .find(|l| !l.is_empty())
        .unwrap_or("no detail")
        .to_string()
}

/// Opens a Live session at `url`, sends `{"setup": setup}`, and waits for `setupComplete`.
/// Closes at once after it, so nothing is spoken. The error is one line for the operator.
pub(crate) async fn open_live(
    url: &str,
    token: &str,
    setup: &Value,
    limit: Duration,
) -> Result<(), String> {
    let mut req = url
        .into_client_request()
        .map_err(|e| format!("bad Live URL: {e}"))?;
    req.headers_mut().insert(
        "authorization",
        format!("Bearer {token}")
            .parse()
            .map_err(|_| "the access token is not a valid header".to_string())?,
    );
    let deadline = tokio::time::Instant::now() + limit;
    let (mut ws, _) = tokio::time::timeout_at(deadline, tokio_tungstenite::connect_async(req))
        .await
        .map_err(|_| format!("Vertex AI did not answer within {} s", limit.as_secs()))?
        .map_err(handshake_error)?;
    ws.send(Message::Text(json!({ "setup": setup }).to_string()))
        .await
        .map_err(|e| format!("Vertex AI closed the connection: {e}"))?;
    loop {
        let next = tokio::time::timeout_at(deadline, ws.next())
            .await
            .map_err(|_| {
                format!(
                    "Vertex AI sent no setupComplete within {} s",
                    limit.as_secs()
                )
            })?;
        let text = match next {
            Some(Ok(Message::Text(t))) => t,
            Some(Ok(Message::Binary(b))) => String::from_utf8_lossy(&b).into_owned(),
            Some(Ok(Message::Close(frame))) => {
                return Err(match frame {
                    Some(f) => format!(
                        "Vertex AI refused the Live setup ({}): {}",
                        u16::from(f.code),
                        crate::watch::clip(&first_line(&f.reason), ERROR_LINE_MAX)
                    ),
                    None => "Vertex AI closed the connection without a reason".to_string(),
                });
            }
            Some(Ok(_)) => continue,
            Some(Err(e)) => return Err(format!("Vertex AI closed the connection: {e}")),
            None => return Err("Vertex AI closed the connection without a reason".to_string()),
        };
        let v: Value = serde_json::from_str(&text).unwrap_or(Value::Null);
        if v.get("setupComplete").is_some() {
            let _ = ws.close(None).await;
            return Ok(());
        }
    }
}

/// A refused WebSocket handshake as one line: the HTTP status and Google's first line.
fn handshake_error(e: tungstenite::Error) -> String {
    match e {
        tungstenite::Error::Http(resp) => {
            let body = resp
                .body()
                .as_deref()
                .map(String::from_utf8_lossy)
                .unwrap_or_default();
            let v: Option<Value> = serde_json::from_str(&body).ok();
            let message = v
                .as_ref()
                .and_then(|v| v.pointer("/error/message"))
                .and_then(Value::as_str)
                .map(str::to_string)
                .unwrap_or_else(|| first_line(&body));
            format!(
                "Vertex AI refused the connection (HTTP {}): {}",
                resp.status().as_u16(),
                crate::watch::clip(&first_line(&message), ERROR_LINE_MAX)
            )
        }
        other => format!("Vertex AI unreachable: {other}"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A key made for these tests only. It belongs to no Google account.
    const TEST_PEM: &str = include_str!("testdata/vertex-test-key.pem");

    fn key(token_uri: &str) -> ServiceAccountKey {
        ServiceAccountKey {
            kind: "service_account".into(),
            project_id: "proj-1".into(),
            private_key_id: "kid-1".into(),
            private_key: TEST_PEM.into(),
            client_email: "talk@proj-1.iam.gserviceaccount.com".into(),
            token_uri: token_uri.into(),
        }
    }

    fn decode(part: &str) -> Value {
        serde_json::from_slice(&URL_SAFE_NO_PAD.decode(part).unwrap()).unwrap()
    }

    #[test]
    fn the_jwt_names_the_account_scope_and_audience_and_its_signature_checks() {
        let k = key("");
        let jwt = jwt_assertion(&k, 1_764_720_000).unwrap();
        let parts: Vec<&str> = jwt.split('.').collect();
        assert_eq!(parts.len(), 3);
        assert_eq!(
            decode(parts[0]),
            json!({"alg": "RS256", "typ": "JWT", "kid": "kid-1"})
        );
        assert_eq!(
            decode(parts[1]),
            json!({
                "iss": "talk@proj-1.iam.gserviceaccount.com",
                "scope": "https://www.googleapis.com/auth/cloud-platform",
                "aud": "https://oauth2.googleapis.com/token",
                "iat": 1_764_720_000, "exp": 1_764_723_600,
            })
        );
        let der = pkcs8_der(TEST_PEM).unwrap();
        let pair = ring::signature::RsaKeyPair::from_pkcs8(&der).unwrap();
        ring::signature::UnparsedPublicKey::new(
            &ring::signature::RSA_PKCS1_2048_8192_SHA256,
            pair.public().as_ref(),
        )
        .verify(
            format!("{}.{}", parts[0], parts[1]).as_bytes(),
            &URL_SAFE_NO_PAD.decode(parts[2]).unwrap(),
        )
        .expect("RS256 signature verifies");
    }

    #[test]
    fn a_bad_private_key_is_named_without_quoting_it() {
        let mut k = key("");
        k.private_key = "-----BEGIN PRIVATE KEY-----\nU0VDUkVU\n-----END PRIVATE KEY-----".into();
        let e = jwt_assertion(&k, 0).unwrap_err();
        assert!(e.contains("not an RSA key"), "{e}");
        assert!(!e.contains("U0VDUkVU"));
        k.private_key = "-----BEGIN PRIVATE KEY-----\n%%%\n-----END PRIVATE KEY-----".into();
        assert!(jwt_assertion(&k, 0).unwrap_err().contains("not PEM"));
    }

    #[test]
    fn locations_map_to_googles_hosts() {
        assert_eq!(
            host("us-central1").unwrap(),
            "us-central1-aiplatform.googleapis.com"
        );
        assert_eq!(host("us").unwrap(), "aiplatform.us.rep.googleapis.com");
        assert_eq!(host("eu").unwrap(), "aiplatform.eu.rep.googleapis.com");
        assert_eq!(host("global").unwrap(), "aiplatform.googleapis.com");
        for bad in ["", "us-central1.evil.com/x", "US", "a b"] {
            assert!(host(bad).is_err(), "{bad}");
        }
        assert_eq!(
            ws_url("us-central1-aiplatform.googleapis.com"),
            "wss://us-central1-aiplatform.googleapis.com/ws/google.cloud.aiplatform.v1beta1.\
             LlmBidiService/BidiGenerateContent"
        );
        assert_eq!(
            model_name("p", "us-central1", "gemini-3.8-live"),
            "projects/p/locations/us-central1/publishers/google/models/gemini-3.8-live"
        );
    }

    #[test]
    fn token_answers_and_refusals() {
        assert_eq!(
            token_of(200, r#"{"access_token":"ya29.a","expires_in":3599}"#, 100),
            Ok(AccessToken {
                token: "ya29.a".into(),
                expires_at: 3699
            })
        );
        assert!(
            token_of(200, "{}", 0)
                .unwrap_err()
                .1
                .contains("without a token")
        );
        assert_eq!(
            token_of(
                400,
                r#"{"error":"invalid_grant","error_description":"Invalid JWT Signature."}"#,
                0
            )
            .unwrap_err(),
            (
                StatusCode::BAD_GATEWAY,
                "Google refused the service account (400): invalid_grant: Invalid JWT Signature."
                    .to_string()
            )
        );
        assert_eq!(
            token_of(503, "\n upstream reset\nmore", 0).unwrap_err().1,
            "Google refused the service account (503): upstream reset"
        );
    }

    /// The token request against a stub of Google's token endpoint: the JWT bearer grant with
    /// a signed assertion, and the cache hands the same token out while 15 minutes are left.
    #[tokio::test]
    async fn a_token_comes_from_the_jwt_grant_and_is_cached_per_key() {
        use axum::{Form, Router, routing::post};
        use std::collections::HashMap;
        use std::sync::Arc;
        use std::sync::atomic::{AtomicUsize, Ordering};
        let calls = Arc::new(AtomicUsize::new(0));
        let seen = calls.clone();
        let app = Router::new().route(
            "/token",
            post(move |Form(f): Form<HashMap<String, String>>| {
                let n = seen.fetch_add(1, Ordering::SeqCst) + 1;
                async move {
                    let ok = f.get("grant_type").map(String::as_str)
                        == Some("urn:ietf:params:oauth:grant-type:jwt-bearer")
                        && f.get("assertion")
                            .is_some_and(|a| a.split('.').count() == 3);
                    if ok {
                        (
                            StatusCode::OK,
                            format!(r#"{{"access_token":"ya29.t{n}","expires_in":3599}}"#),
                        )
                    } else {
                        (
                            StatusCode::BAD_REQUEST,
                            r#"{"error":"invalid_request"}"#.into(),
                        )
                    }
                }
            }),
        );
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url = format!("http://{}/token", listener.local_addr().unwrap());
        tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
        let http = reqwest::Client::new();
        let k = key(&url);
        let first = access_token(&http, &k).await.unwrap();
        assert_eq!(first.token, "ya29.t1");
        assert_eq!(access_token(&http, &k).await.unwrap(), first);
        assert_eq!(calls.load(Ordering::SeqCst), 1);
        // Another key does not get this key's token.
        let mut other = key(&url);
        other.client_email = "other@proj-1.iam.gserviceaccount.com".into();
        assert_eq!(access_token(&http, &other).await.unwrap().token, "ya29.t2");
        // Unreachable: a 502 that says so.
        let (code, msg) = fetch_token(&http, &k, "http://127.0.0.1:1/token", 0)
            .await
            .unwrap_err();
        assert_eq!(code, StatusCode::BAD_GATEWAY);
        assert!(msg.starts_with("Vertex AI unreachable"), "{msg}");
    }

    /// The Settings test against a stub Live endpoint: the bearer token in the handshake, the
    /// setup as the first message, and Google's close reason passed on.
    #[tokio::test]
    async fn a_live_setup_is_accepted_or_its_close_reason_passed_on() {
        use axum::{
            Router,
            extract::ws::{CloseFrame, Message as AxMessage, WebSocketUpgrade},
            http::HeaderMap,
            response::IntoResponse,
            routing::get,
        };
        async fn live(headers: HeaderMap, ws: WebSocketUpgrade) -> axum::response::Response {
            let auth = headers
                .get("authorization")
                .and_then(|v| v.to_str().ok())
                .unwrap_or("")
                .to_string();
            if auth != "Bearer good" && auth != "Bearer badmodel" {
                return (
                    StatusCode::UNAUTHORIZED,
                    r#"{"error":{"message":"bad token"}}"#,
                )
                    .into_response();
            }
            ws.on_upgrade(move |mut s| async move {
                let Some(Ok(AxMessage::Text(t))) = s.recv().await else {
                    return;
                };
                let v: Value = serde_json::from_str(&t).unwrap();
                if auth == "Bearer good" && v["setup"]["model"] == "m" {
                    let _ = s
                        .send(AxMessage::Text(r#"{"setupComplete":{}}"#.into()))
                        .await;
                } else {
                    let _ = s
                        .send(AxMessage::Close(Some(CloseFrame {
                            code: 1008,
                            reason: "Publisher Model `m` not found.".into(),
                        })))
                        .await;
                }
                while s.recv().await.is_some() {}
            })
        }
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let url = format!("ws://{}/live", listener.local_addr().unwrap());
        tokio::spawn(async move {
            axum::serve(listener, Router::new().route("/live", get(live)))
                .await
                .unwrap()
        });
        let setup = json!({"model": "m"});
        let limit = Duration::from_secs(5);
        assert_eq!(open_live(&url, "good", &setup, limit).await, Ok(()));
        assert_eq!(
            open_live(&url, "badmodel", &setup, limit)
                .await
                .unwrap_err(),
            "Vertex AI refused the Live setup (1008): Publisher Model `m` not found."
        );
        assert_eq!(
            open_live(&url, "nope", &setup, limit).await.unwrap_err(),
            "Vertex AI refused the connection (HTTP 401): bad token"
        );
        assert!(
            open_live("ws://127.0.0.1:1/x", "good", &setup, limit)
                .await
                .unwrap_err()
                .starts_with("Vertex AI unreachable")
        );
    }
}
