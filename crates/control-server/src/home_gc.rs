//! The orphan home sweep: destroy every home dataset that no clone owns any more.
//!
//! A clone delete removes the row even when its dataset destroy fails, and before this
//! sweep nothing ever came back for the dataset. Two failures made that common:
//!
//! - **Fork parents.** A fork is a `zfs clone` of `<parent>@fork-<child>-<ts>`, so the
//!   parent cannot be destroyed while any fork child lives. Deleting the parent first
//!   kept its dataset, and deleting the children later never revisited it — a whole
//!   chain of forks stayed on disk. This sweep runs after every delete, so the parent
//!   goes as soon as its last child does, and the chain unwinds leaf-first.
//!   A parent whose fork is still live does not wait for that fork: the sweep
//!   `zfs promote`s the fork made from its newest snapshot. The parent's snapshots move
//!   onto that fork (every other fork now reads from there), the parent is left with
//!   none, and the next round destroys it. What it frees is the data the parent wrote
//!   after its last fork; on 2026-11-23, 18 such parents in CT 204 held ~180 GiB.
//! - **Busy mounts.** Copies of a home's mounts in other mount namespaces keep the
//!   dataset busy. [`crate::clone_home::CloneHome::destroy`] now detaches those and
//!   retries; a home that is still busy is retried on the next sweep. Copies on the
//!   Proxmox HOST are out of reach; homes are `canmount=noauto` so the host never mounts
//!   them ([`crate::zfs::pin_noauto`]).
//!
//! The sweep is reactive, not timed. Only a delete makes a new orphan (its row goes), so
//! every delete runs one. The boot sweep catches what an older build or a crash left, and
//! a home that stayed busy, which the next delete or boot retries. Nothing else wakes it.
//!
//! Keeping the row as a "zombie" until the dataset is gone was the alternative. The
//! sweep is used instead because it also clears what older builds leaked, and because
//! it needs no row state that every list, guard and UI path would have to filter out.
//!
//! What counts as an orphan is deliberately narrow. A dataset is destroyed only when
//! ALL of these hold:
//! - it is a direct child of `docker.homes_parent` (the CT can see the whole pool),
//! - its mountpoint is the one this server pins (`/srv/rmng-homes/<id>`),
//! - no state row has its id, no container has its name, and no running operation
//!   targets or forks from it,
//! - no other dataset was cloned from it (it would fail anyway; this keeps the order).
//!
//! A promote is only done for such an orphan, and only on a fork no running operation
//! acts on. It copies and destroys nothing: the live fork keeps every file it has, and
//! only its space accounting grows by the snapshots it takes over.
//!
//! No age guard is needed for a dataset a create or fork is still building: the flow
//! files its operation before it makes the dataset, and the sweep lists the datasets
//! before it reads state, so such a dataset always comes with a running operation.
//!
//! The sweep refuses to run while `state.json` failed to parse (the in-memory fleet may
//! be empty then) or when the container list cannot be read. The homes parent must
//! belong to this server alone: a second server on the same parent would see the
//! first one's homes as orphans.
//!
//! The same pass drops `fork-*` snapshots that nothing was cloned from — a fork whose
//! origin-snapshot cleanup failed left one behind on its source.

use std::collections::{HashMap, HashSet};

use wire::OperationStatus;

use crate::app::App;
use crate::clone_home::CloneHome;
use crate::zfs::{HomeDataset, HomeSnapshot};

/// The snapshot prefix the fork path uses ([`crate::provision::fork_clone`]).
const FORK_SNAP_PREFIX: &str = "fork-";

/// One sweep at a time: two would race to destroy the same chain.
static SWEEP: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

/// The boot sweep: whatever an older build or a crash left behind. The boot task runs
/// it once the fleet is up. First, homes of older builds get `canmount=noauto`, so the
/// host's next reboot does not mount them on the host ([`crate::zfs::pin_noauto`]).
pub(crate) async fn boot(app: &App) {
    let parent = app.config().docker.homes_parent.clone();
    match tokio::task::spawn_blocking(move || crate::zfs::pin_noauto(&parent)).await {
        Ok(Ok(0)) => {}
        Ok(Ok(n)) => tracing::info!(target: "home_gc", "set canmount=noauto on {n} homes"),
        Ok(Err(e)) => tracing::warn!(target: "home_gc", "setting canmount=noauto: {e:#}"),
        Err(e) => tracing::warn!(target: "home_gc", "setting canmount=noauto: {e}"),
    }
    sweep(app).await;
}

/// Sweep now, in the background. The delete job calls this once the row is gone, so a
/// fork parent kept only for this child goes right after it.
pub(crate) fn kick(app: &App) {
    let app = app.clone();
    tokio::spawn(async move { sweep(&app).await });
}

/// What keeps a dataset alive no matter what ZFS says.
#[derive(Default)]
struct Owners {
    /// Ids with a state row, a container, or a running operation on them.
    ids: HashSet<String>,
    /// Ids a running operation acts on (target or source): their snapshots are in use.
    busy: HashSet<String>,
}

/// The work one sweep will do, in order.
#[derive(Debug, Default, PartialEq)]
struct Plan {
    /// Orphan ids, leaf-first: no entry has a fork child later in the list.
    datasets: Vec<String>,
    /// Stray `fork-*` snapshots on datasets that stay.
    snapshots: Vec<String>,
    /// Forks to `zfs promote`, one per orphan that only a fork keeps alive. Done after
    /// the destroys; the orphan then goes in the next round.
    promotions: Vec<String>,
}

/// A bound on rounds per sweep. Each round that promotes frees at least one orphan for
/// the next, so a sweep ends long before this; it only guards against a ZFS surprise.
const MAX_ROUNDS: usize = 32;

async fn sweep(app: &App) {
    let _one = SWEEP.lock().await;
    for _ in 0..MAX_ROUNDS {
        if !sweep_round(app).await {
            break;
        }
    }
}

/// One list → plan → execute pass. True when it promoted a fork, so another round can
/// destroy the orphan that fork kept alive.
async fn sweep_round(app: &App) -> bool {
    let parent = app.config().docker.homes_parent.clone();
    // List the datasets BEFORE reading state. A create files its operation before it
    // makes its dataset, so any dataset in this listing that belongs to a create in
    // flight has that operation in the state read below.
    let listed = {
        let parent = parent.clone();
        tokio::task::spawn_blocking(move || {
            Ok::<_, anyhow::Error>((
                crate::zfs::list_homes(&parent)?,
                crate::zfs::list_snapshots(&parent)?,
            ))
        })
        .await
    };
    let (homes, snaps) = match listed {
        Ok(Ok(v)) => v,
        Ok(Err(e)) => {
            tracing::warn!(target: "home_gc", "listing {parent}: {e:#}");
            return false;
        }
        Err(e) => {
            tracing::warn!(target: "home_gc", "listing {parent}: {e}");
            return false;
        }
    };
    if app.store.is_degraded() {
        tracing::warn!(target: "home_gc", "state.json does not parse; not sweeping");
        return false;
    }
    let state = app.store.get();
    let containers = match app.docker.container_names().await {
        Ok(c) => c,
        Err(e) => {
            tracing::warn!(target: "home_gc", "not sweeping: {e:#}");
            return false;
        }
    };
    let mut owners = Owners::default();
    owners.ids.extend(state.hosts.iter().map(|h| h.id.clone()));
    owners.ids.extend(containers);
    for op in state
        .operations
        .iter()
        .filter(|o| o.status == OperationStatus::Running)
    {
        owners.busy.insert(op.target.clone());
        owners.busy.extend(op.source.clone());
    }
    owners.ids.extend(owners.busy.iter().cloned());

    let plan = plan(&homes, &snaps, &owners);
    if plan == Plan::default() {
        return false;
    }
    let origins: HashMap<String, Option<String>> =
        homes.into_iter().map(|h| (h.id, h.origin)).collect();
    tokio::task::spawn_blocking(move || execute(&parent, plan, &origins))
        .await
        .unwrap_or(false)
}

/// Destroy what the plan names, then promote. A dataset whose fork child failed to go
/// is skipped: it would only fail with "dependent clones". True when a promote worked.
fn execute(parent: &str, plan: Plan, origins: &HashMap<String, Option<String>>) -> bool {
    let mut kept: HashSet<String> = HashSet::new();
    for id in &plan.datasets {
        let has_kept_child = origins.iter().any(|(child, origin)| {
            kept.contains(child)
                && origin.as_deref().and_then(snapshot_dataset)
                    == Some(dataset_of(parent, id).as_str())
        });
        if has_kept_child {
            kept.insert(id.clone());
            continue;
        }
        let home = CloneHome::new(parent, id);
        // Unmount a stale merged view first: it pins the dataset busy.
        home.teardown();
        match home.destroy(true) {
            Ok(()) => {
                tracing::info!(target: "home_gc", "destroyed orphan home {}", home.dataset());
                if let Some(snap) = origins.get(id).cloned().flatten() {
                    // Its parent may already be gone with it; only a live one keeps it.
                    if let Err(e) = home.drop_snapshot(&snap) {
                        if !crate::zfs::is_missing(&e) {
                            tracing::warn!(target: "home_gc", "keeping {snap}: {e:#}");
                        }
                    }
                }
            }
            Err(e) if crate::zfs::is_missing(&e) => {}
            Err(e) => {
                tracing::warn!(target: "home_gc", "keeping orphan home {}: {e:#}", home.dataset());
                kept.insert(id.clone());
            }
        }
    }
    for snap in &plan.snapshots {
        match crate::zfs::destroy_snapshot_if_unreferenced(parent, snap) {
            Ok(()) => tracing::info!(target: "home_gc", "destroyed stray snapshot {snap}"),
            Err(e) if crate::zfs::is_missing(&e) => {}
            Err(e) => tracing::warn!(target: "home_gc", "keeping stray snapshot {snap}: {e:#}"),
        }
    }
    let mut promoted = false;
    for id in &plan.promotions {
        match crate::zfs::promote(parent, id) {
            Ok(()) => {
                let from = origins.get(id).cloned().flatten().unwrap_or_default();
                tracing::info!(
                    target: "home_gc",
                    "promoted {} (was a clone of {from}) so its deleted parent can go",
                    dataset_of(parent, id)
                );
                promoted = true;
            }
            Err(e) => tracing::warn!(target: "home_gc", "promoting {id}: {e:#}"),
        }
    }
    promoted
}

fn dataset_of(parent: &str, id: &str) -> String {
    crate::zfs::dataset_name(parent, id)
}

/// The dataset half of `name@snap`.
fn snapshot_dataset(snap: &str) -> Option<&str> {
    snap.split_once('@').map(|(ds, _)| ds)
}

/// The id half of `<parent>/<id>`, for a dataset named in an origin.
fn id_of(ds: &str) -> &str {
    ds.rsplit('/').next().unwrap_or(ds)
}

/// Decide what one sweep destroys. Pure, so every guard is unit-tested.
fn plan(homes: &[HomeDataset], snaps: &[HomeSnapshot], owners: &Owners) -> Plan {
    // How many datasets were cloned from each id. Every dataset counts, owned or not.
    let mut children: HashMap<&str, usize> = HashMap::new();
    for h in homes {
        if let Some(ds) = h.origin.as_deref().and_then(snapshot_dataset) {
            *children.entry(id_of(ds)).or_default() += 1;
        }
    }
    let mut candidates: Vec<&HomeDataset> = homes
        .iter()
        .filter(|h| !owners.ids.contains(&h.id) && h.mountpoint == crate::zfs::dataset_dir(&h.id))
        .collect();
    // Leaf-first: take every candidate with no children left, drop it from its parent's
    // count, repeat. What never reaches zero hangs off an owned clone and stays.
    let mut datasets = Vec::new();
    loop {
        let (free, rest): (Vec<&HomeDataset>, Vec<&HomeDataset>) = candidates
            .into_iter()
            .partition(|h| children.get(h.id.as_str()).copied().unwrap_or(0) == 0);
        if free.is_empty() {
            candidates = rest;
            break;
        }
        for h in free {
            if let Some(ds) = h.origin.as_deref().and_then(snapshot_dataset) {
                if let Some(n) = children.get_mut(id_of(ds)) {
                    *n -= 1;
                }
            }
            datasets.push(h.id.clone());
        }
        candidates = rest;
    }
    // What is left hangs off a live fork (directly, or through another orphan). For
    // each orphan whose forks are all live, promote the fork made from its newest
    // snapshot: every older snapshot moves with it, so the orphan has none left and the
    // next round destroys it. An orphan with an orphan fork waits until that fork is
    // gone. Promoting both ends of an orphan chain in one round undoes itself: on
    // 2026-11-23, CT 206 swapped `haoran-dev-751` and `haoran-template-oct` back and forth
    // for every round of a sweep. The deepest orphan of a chain always has only live
    // forks, so every round still frees one orphan per chain.
    let pinned: HashSet<&str> = candidates.iter().map(|h| h.id.as_str()).collect();
    // Each home's forks, without those this round destroys: no fork to promote.
    let mut forks: HashMap<&str, Vec<&HomeDataset>> = HashMap::new();
    for h in homes.iter().filter(|h| !datasets.contains(&h.id)) {
        if let Some(ds) = h.origin.as_deref().and_then(snapshot_dataset) {
            forks.entry(id_of(ds)).or_default().push(h);
        }
    }
    let txg: HashMap<&str, u64> = snaps
        .iter()
        .map(|s| (s.name.as_str(), s.createtxg))
        .collect();
    let mut promotions = Vec::new();
    for orphan in &candidates {
        let mine = forks
            .get(orphan.id.as_str())
            .map(Vec::as_slice)
            .unwrap_or_default();
        if mine.iter().any(|f| pinned.contains(f.id.as_str())) {
            continue;
        }
        let newest = mine
            .iter()
            .map(|h| {
                let origin = h.origin.as_deref().unwrap_or_default();
                (txg.get(origin).copied().unwrap_or(0), *h)
            })
            .max_by_key(|(t, h)| (*t, std::cmp::Reverse(h.id.as_str())));
        if let Some((_, fork)) = newest {
            if !owners.busy.contains(&fork.id) {
                promotions.push(fork.id.clone());
            }
        }
    }
    let doomed: HashSet<&str> = datasets.iter().map(String::as_str).collect();
    let snapshots = snaps
        .iter()
        .filter(|s| {
            let Some((ds, name)) = s.name.split_once('@') else {
                return false;
            };
            let id = id_of(ds);
            name.starts_with(FORK_SNAP_PREFIX)
                && !s.has_clones
                && !owners.busy.contains(id)
                // An orphan's own snapshots go with its `destroy -r`.
                && !doomed.contains(id)
        })
        .map(|s| s.name.clone())
        .collect();
    Plan {
        datasets,
        snapshots,
        promotions,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const P: &str = "rpool/rmng-homes-101";

    fn home(id: &str, origin: Option<&str>) -> HomeDataset {
        HomeDataset {
            id: id.into(),
            origin: origin.map(|o| format!("{P}/{o}")),
            mountpoint: format!("/srv/rmng-homes/{id}"),
        }
    }

    fn snap(name: &str, has_clones: bool) -> HomeSnapshot {
        HomeSnapshot {
            name: format!("{P}/{name}"),
            has_clones,
            createtxg: 0,
        }
    }

    fn snap_at(name: &str, createtxg: u64) -> HomeSnapshot {
        HomeSnapshot {
            name: format!("{P}/{name}"),
            has_clones: true,
            createtxg,
        }
    }

    fn owners(ids: &[&str]) -> Owners {
        Owners {
            ids: ids.iter().map(|s| s.to_string()).collect(),
            busy: HashSet::new(),
        }
    }

    #[test]
    fn an_owned_home_is_never_swept() {
        let homes = [home("live", None), home("gone", None)];
        let p = plan(&homes, &[], &owners(&["live"]));
        assert_eq!(p.datasets, vec!["gone".to_string()]);
    }

    #[test]
    fn a_fork_chain_unwinds_leaf_first() {
        // a ← b ← c, none owned: c, then b, then a.
        let homes = [
            home("a", None),
            home("b", Some("a@fork-b-1")),
            home("c", Some("b@fork-c-2")),
        ];
        let p = plan(&homes, &[], &owners(&[]));
        assert_eq!(p.datasets, vec!["c", "b", "a"]);
    }

    #[test]
    fn an_orphan_parent_waits_for_its_live_fork() {
        // The bug in the issue: parent deleted first, child still live.
        let homes = [
            home("parent", None),
            home("child", Some("parent@fork-child-1")),
        ];
        let p = plan(&homes, &[], &owners(&["child"]));
        assert!(p.datasets.is_empty());
        // It is not destroyed yet: its live fork is promoted first.
        assert_eq!(p.promotions, vec!["child"]);
        // Once the child is deleted too, the parent goes.
        let homes = [home("parent", None)];
        let p = plan(&homes, &[], &owners(&[]));
        assert_eq!(p.datasets, vec!["parent"]);
    }

    #[test]
    fn a_dataset_with_a_foreign_mountpoint_is_kept() {
        let mut h = home("x", None);
        h.mountpoint = "/somewhere/else".into();
        assert!(plan(&[h], &[], &owners(&[])).datasets.is_empty());
    }

    #[test]
    fn stray_fork_snapshots_on_live_homes_go_but_nothing_else() {
        let homes = [home("live", None), home("gone", None)];
        let snaps = [
            snap("live@fork-x-1", false), // stray → goes
            snap("live@fork-y-2", true),  // a clone uses it → stays
            snap("live@manual", false),   // not ours → stays
            snap("gone@fork-z-3", false), // goes with `destroy -r gone`
        ];
        let p = plan(&homes, &snaps, &owners(&["live"]));
        assert_eq!(p.snapshots, vec![format!("{P}/live@fork-x-1")]);
    }

    #[test]
    fn a_fork_in_flight_keeps_its_source_snapshot() {
        let homes = [home("src", None)];
        let snaps = [snap("src@fork-new-1", false)];
        let mut o = owners(&["src"]);
        o.busy.insert("src".into());
        assert!(plan(&homes, &snaps, &o).snapshots.is_empty());
    }

    #[test]
    fn a_deleted_parent_promotes_the_fork_of_its_newest_snapshot() {
        // `old` and `new` are live forks of the deleted `parent`; `new` was forked
        // later, so promoting it moves both snapshots and frees `parent`.
        let homes = [
            home("parent", None),
            home("new", Some("parent@fork-new-2")),
            home("old", Some("parent@fork-old-1")),
        ];
        let snaps = [
            snap_at("parent@fork-old-1", 10),
            snap_at("parent@fork-new-2", 20),
        ];
        let p = plan(&homes, &snaps, &owners(&["old", "new"]));
        assert!(p.datasets.is_empty());
        assert_eq!(p.promotions, vec!["new"]);
    }

    #[test]
    fn a_fork_a_running_operation_acts_on_is_not_promoted() {
        let homes = [
            home("parent", None),
            home("child", Some("parent@fork-child-1")),
        ];
        let mut o = owners(&["child"]);
        o.busy.insert("child".into());
        let p = plan(&homes, &[snap_at("parent@fork-child-1", 1)], &o);
        assert!(p.promotions.is_empty());
    }

    #[test]
    fn a_fork_destroyed_this_round_is_not_promoted() {
        // `dead` goes this round; `live` is the fork to promote, though `dead` is newer.
        let homes = [
            home("parent", None),
            home("live", Some("parent@fork-live-1")),
            home("dead", Some("parent@fork-dead-2")),
        ];
        let snaps = [
            snap_at("parent@fork-live-1", 10),
            snap_at("parent@fork-dead-2", 20),
        ];
        let p = plan(&homes, &snaps, &owners(&["live"]));
        assert_eq!(p.datasets, vec!["dead"]);
        assert_eq!(p.promotions, vec!["live"]);
    }

    #[test]
    fn a_chain_of_deleted_parents_promotes_only_at_its_deep_end() {
        // a ← b ← live, `a` and `b` deleted: only `live` is promoted (for `b`). Promoting
        // `b` for `a` in the same round swaps `b` and `live` back (seen on CT 206).
        let homes = [
            home("a", None),
            home("b", Some("a@fork-b-1")),
            home("live", Some("b@fork-live-2")),
        ];
        let snaps = [snap_at("a@fork-b-1", 1), snap_at("b@fork-live-2", 2)];
        let p = plan(&homes, &snaps, &owners(&["live"]));
        assert!(p.datasets.is_empty());
        assert_eq!(p.promotions, vec!["live"]);
        // After that promote, `b` is a clone of `live` with no snapshots: it goes, and
        // `live` now reads from `a`, so the same round promotes `live` for `a`.
        let homes = [
            home("a", None),
            home("live", Some("a@fork-b-1")),
            home("b", Some("live@fork-live-2")),
        ];
        let snaps = [snap_at("a@fork-b-1", 1), snap_at("live@fork-live-2", 2)];
        let p = plan(&homes, &snaps, &owners(&["live"]));
        assert_eq!(p.datasets, vec!["b"]);
        assert_eq!(p.promotions, vec!["live"]);
    }

    #[test]
    fn a_live_home_never_has_its_fork_promoted() {
        let homes = [home("live", None), home("fork", Some("live@fork-fork-1"))];
        let p = plan(
            &homes,
            &[snap_at("live@fork-fork-1", 1)],
            &owners(&["live", "fork"]),
        );
        assert_eq!(p, Plan::default());
    }
}
