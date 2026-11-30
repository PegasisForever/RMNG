package dev.rmng.watch.wear.face

/**
 * The Watch Face Format expressions that the RMNG face uses, evaluated the way the reference
 * page describes them: numbers, "strings", [SOURCES], the comparison, logic and arithmetic
 * operators, `?:`, and the functions in [functions]. A division by zero is 0.
 *
 * Anything else throws, so the face cannot use an expression these tests do not understand.
 * Values are [Double], [String] or [Boolean].
 */
internal class FaceExpr(
    private val source: (String) -> Any,
    private val functions: Map<String, (List<Any>) -> Any> = emptyMap(),
) {
    fun eval(text: String): Any {
        val p = Parser(tokenize(text))
        val v = p.ternary()
        check(p.done()) { "unparsed input in expression: $text" }
        return v
    }

    fun number(text: String): Double = num(eval(text))

    fun bool(text: String): Boolean = truthy(eval(text))

    private sealed interface Tok {
        data class Num(val v: Double) : Tok
        data class Str(val v: String) : Tok
        data class Src(val name: String) : Tok
        data class Ident(val name: String) : Tok
        data class Op(val op: String) : Tok
    }

    private fun tokenize(s: String): List<Tok> {
        val out = mutableListOf<Tok>()
        var i = 0
        val ops = listOf("==", "!=", "<=", ">=", "&&", "||", "<", ">", "!", "+", "-", "*", "/", "?", ":", "(", ")", ",")
        while (i < s.length) {
            val c = s[i]
            when {
                c.isWhitespace() -> i++
                c.isDigit() || (c == '.' && i + 1 < s.length && s[i + 1].isDigit()) -> {
                    val start = i
                    while (i < s.length && (s[i].isDigit() || s[i] == '.')) i++
                    out += Tok.Num(s.substring(start, i).toDouble())
                }
                c == '"' -> {
                    val end = s.indexOf('"', i + 1)
                    check(end > i) { "unterminated string in $s" }
                    out += Tok.Str(s.substring(i + 1, end))
                    i = end + 1
                }
                c == '[' -> {
                    val end = s.indexOf(']', i + 1)
                    check(end > i) { "unterminated source in $s" }
                    out += Tok.Src(s.substring(i + 1, end))
                    i = end + 1
                }
                c.isLetter() -> {
                    val start = i
                    while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '_')) i++
                    out += Tok.Ident(s.substring(start, i))
                }
                else -> {
                    val op = ops.firstOrNull { s.startsWith(it, i) } ?: error("unknown character '$c' in $s")
                    out += Tok.Op(op)
                    i += op.length
                }
            }
        }
        return out
    }

    private inner class Parser(private val toks: List<Tok>) {
        private var i = 0

        fun done() = i == toks.size

        private fun peekOp(vararg ops: String): String? = (toks.getOrNull(i) as? Tok.Op)?.op?.takeIf { it in ops }

        private fun expect(op: String) {
            check(peekOp(op) != null) { "expected '$op' at token $i" }
            i++
        }

        fun ternary(): Any {
            val cond = or()
            if (peekOp("?") == null) return cond
            i++
            val a = ternary()
            expect(":")
            val b = ternary()
            return if (truthy(cond)) a else b
        }

        private fun or(): Any {
            var v = and()
            while (peekOp("||") != null) { i++; val r = and(); v = truthy(v) || truthy(r) }
            return v
        }

        private fun and(): Any {
            var v = eq()
            while (peekOp("&&") != null) { i++; val r = eq(); v = truthy(v) && truthy(r) }
            return v
        }

        private fun eq(): Any {
            var v = rel()
            while (true) {
                val op = peekOp("==", "!=") ?: return v
                i++
                val r = rel()
                v = if (op == "==") same(v, r) else !same(v, r)
            }
        }

        private fun rel(): Any {
            var v = add()
            while (true) {
                val op = peekOp("<", "<=", ">", ">=") ?: return v
                i++
                val a = num(v)
                val b = num(add())
                v = when (op) { "<" -> a < b; "<=" -> a <= b; ">" -> a > b; else -> a >= b }
            }
        }

        private fun add(): Any {
            var v = mul()
            while (true) {
                val op = peekOp("+", "-") ?: return v
                i++
                val r = mul()
                v = if (op == "+") num(v) + num(r) else num(v) - num(r)
            }
        }

        private fun mul(): Any {
            var v = unary()
            while (true) {
                val op = peekOp("*", "/") ?: return v
                i++
                val r = num(unary())
                v = if (op == "*") num(v) * r else if (r == 0.0) 0.0 else num(v) / r
            }
        }

        private fun unary(): Any = when (peekOp("!", "-")) {
            "!" -> { i++; !truthy(unary()) }
            "-" -> { i++; -num(unary()) }
            else -> primary()
        }

        private fun primary(): Any = when (val t = toks.getOrNull(i++) ?: error("expression ends early")) {
            is Tok.Num -> t.v
            is Tok.Str -> t.v
            is Tok.Src -> source(t.name)
            is Tok.Ident -> {
                val f = functions[t.name] ?: error("unsupported function ${t.name}()")
                expect("(")
                val args = mutableListOf<Any>()
                if (peekOp(")") == null) {
                    args += ternary()
                    while (peekOp(",") != null) { i++; args += ternary() }
                }
                expect(")")
                f(args)
            }
            is Tok.Op -> {
                check(t.op == "(") { "unexpected '${t.op}'" }
                val v = ternary()
                expect(")")
                v
            }
        }
    }

    companion object {
        fun num(v: Any): Double = when (v) {
            is Double -> v
            is Boolean -> if (v) 1.0 else 0.0
            is String -> v.toDoubleOrNull() ?: error("not a number: \"$v\"")
            else -> error("not a number: $v")
        }

        fun truthy(v: Any): Boolean = when (v) {
            is Boolean -> v
            is Double -> v != 0.0
            is String -> v.isNotEmpty() && v != "0" && !v.equals("false", ignoreCase = true)
            else -> error("not a truth value: $v")
        }

        /** Numbers compare as numbers, so "2" equals 2. Anything else compares as text. */
        fun same(a: Any, b: Any): Boolean {
            val x = (a as? Double) ?: (a as? String)?.toDoubleOrNull()
            val y = (b as? Double) ?: (b as? String)?.toDoubleOrNull()
            return if (x != null && y != null) x == y else text(a) == text(b)
        }

        /** How a value prints in a Template: whole numbers without a decimal point. */
        fun text(v: Any): String = when (v) {
            is Double -> if (v == Math.floor(v) && !v.isInfinite()) v.toLong().toString() else v.toString()
            else -> v.toString()
        }
    }
}
