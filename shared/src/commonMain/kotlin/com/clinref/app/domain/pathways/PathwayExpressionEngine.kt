package com.clinref.app.domain.pathways

import kotlin.math.abs
import kotlin.math.exp

/**
 * Pure Kotlin tokenizer, recursive-descent parser, and evaluator for all expressions
 * appearing in `utdpathways.db` (`contentLink.autoRouteFormula`, `extensionLink.formula`,
 * `function.expression`, `if.expression`, and `decision.options[].value`).
 *
 * Supported functions (audited across all 1,888 expressions in the database):
 * - `round(x, decimals = 0)`
 * - `tfFormat(x, decimals = 1)` (fixed-decimal string matching `vendor-wk.js`)
 * - `exp(x)`
 * - `smallerEq(a, b)`
 */
object PathwayExpressionEngine {
    private const val EPS = 1e-9

    sealed interface EvalResult {
        data class Success(val value: PathwayValue?) : EvalResult
        data class Error(val message: String) : EvalResult
    }

    data class Assignment(
        val targetVariable: String,
        val rhsExpression: String
    )

    private val supportedFunctions = setOf("round", "tfFormat", "exp", "smallerEq")
    private val assignmentRegex = Regex("""^\s*\$\(([A-Za-z0-9_.-]+)\)\s*=(?!=)\s*(.+)$""", RegexOption.DOT_MATCHES_ALL)
    private val mentionAttrIdRegex = Regex("""data-id\s*=\s*["']([A-Za-z0-9_.-]+)["']""", RegexOption.IGNORE_CASE)
    private val mentionAttrTypeRegex = Regex("""data-type\s*=\s*["']mention["']""", RegexOption.IGNORE_CASE)
    private val templateTokenRegex = Regex(
        """<span([^>]*)>.*?</span>|\$\(\s*((?:[A-Za-z0-9_.<>-]|&[a-zA-Z]+;)+)\s*(?:\|\s*(?:"([^"]*)"|'([^']*)'|&quot;(.*?)&quot;)\s*)?\)""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )

    /** Decodes HTML entities and normalizes non-breaking spaces commonly found in DB expressions. */
    fun normalizeExpressionText(raw: String): String {
        return decodeHtmlEntities(raw)
            .replace('\u00A0', ' ')
            .replace('\u200B', ' ')
            .trim()
    }

    /** Parses `$(var) = rhs` assignment expressions used by `function` inner nodes. */
    fun parseAssignment(raw: String): Assignment? {
        val normalized = normalizeExpressionText(raw)
        val match = assignmentRegex.matchEntire(normalized) ?: return null
        return Assignment(
            targetVariable = match.groupValues[1],
            rhsExpression = match.groupValues[2].trim()
        )
    }

    /** Evaluates an expression and returns typed [EvalResult]. Never throws on malformed input. */
    fun evaluate(raw: String, variables: Map<String, PathwayValue>): EvalResult {
        val normalized = normalizeExpressionText(raw)
        if (normalized.isEmpty()) return EvalResult.Success(null)
        return try {
            val tokens = tokenize(normalized)
            val parser = Parser(tokens)
            val ast = parser.parseExpression()
            if (!parser.isAtEnd()) {
                return EvalResult.Error("Unexpected token '${parser.peek().raw}' in '$normalized'")
            }
            EvalResult.Success(evalNode(ast, variables))
        } catch (e: ParseException) {
            EvalResult.Error(e.message ?: "Parse error in '$normalized'")
        } catch (e: Exception) {
            EvalResult.Error(e.message ?: "Evaluation error in '$normalized'")
        }
    }

    /** Evaluates a boolean condition expression; returns `false` on error or null. */
    fun evaluateBoolean(raw: String, variables: Map<String, PathwayValue>): Boolean {
        return when (val result = evaluate(raw, variables)) {
            is EvalResult.Success -> result.value?.asBoolean() ?: false
            is EvalResult.Error -> false
        }
    }

    /** Evaluates a `function` node assignment `$(target) = rhs` and returns `(varName, value)`. */
    fun evaluateAssignment(raw: String, variables: Map<String, PathwayValue>): Pair<String, PathwayValue>? {
        val assignment = parseAssignment(raw) ?: return null
        val result = evaluate(assignment.rhsExpression, variables) as? EvalResult.Success ?: return null
        val value = result.value ?: return null
        return assignment.targetVariable to value
    }

    /** Validates that an expression parses cleanly and calls only supported functions. */
    fun parseCheck(raw: String): String? {
        val normalized = normalizeExpressionText(raw)
        if (normalized.isEmpty()) return null
        val exprToParse = parseAssignment(normalized)?.rhsExpression ?: normalized
        return try {
            val tokens = tokenize(exprToParse)
            val parser = Parser(tokens)
            val ast = parser.parseExpression()
            if (!parser.isAtEnd()) return "Unexpected token '${parser.peek().raw}'"
            validateFunctions(ast)
        } catch (e: ParseException) {
            e.message ?: "Parse error"
        }
    }

    private fun validateFunctions(expr: Expr): String? = when (expr) {
        is Expr.Literal, is Expr.VarRef -> null
        is Expr.Unary -> validateFunctions(expr.operand)
        is Expr.Binary -> validateFunctions(expr.left) ?: validateFunctions(expr.right)
        is Expr.Call -> {
            if (expr.name !in supportedFunctions) "Unsupported function '${expr.name}'"
            else expr.args.firstNotNullOfOrNull { validateFunctions(it) }
        }
    }

    /**
     * Substitutes `$(var)`, `$(var|"default")`, and `<span data-type="mention" data-id="var">`
     * placeholders in a single pass so variable values containing `$(...)` are never re-expanded.
     */
    fun interpolateVariables(
        template: String,
        variables: Map<String, PathwayValue>,
        unsetFallback: String = "—"
    ): String {
        if (!template.contains("$(") && !template.contains("mention", ignoreCase = true)) return template
        return templateTokenRegex.replace(template) { m ->
            val spanAttrs = m.groupValues[1]
            if (spanAttrs.isNotEmpty()) {
                if (!mentionAttrTypeRegex.containsMatchIn(spanAttrs)) return@replace m.value
                val id = mentionAttrIdRegex.find(spanAttrs)?.groupValues?.get(1) ?: return@replace m.value
                variables[id]?.asDisplayString() ?: unsetFallback
            } else {
                val varName = decodeHtmlEntities(m.groupValues[2])
                val explicitFallback = when {
                    m.groups[3] != null -> decodeHtmlEntities(m.groupValues[3])
                    m.groups[4] != null -> decodeHtmlEntities(m.groupValues[4])
                    m.groups[5] != null -> decodeHtmlEntities(m.groupValues[5])
                    else -> null
                }
                val resolved = variables[varName]?.asDisplayString() ?: explicitFallback ?: unsetFallback
                // Deduplicate trailing '%' when a template already writes `$(var)%` (e.g. PSI 120057 Classes II-V).
                if (resolved.endsWith('%') && m.range.last + 1 < template.length && template[m.range.last + 1] == '%') {
                    resolved.dropLast(1)
                } else {
                    resolved
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Tokenizer
    // ------------------------------------------------------------------

    private enum class TokenType {
        NUMBER, STRING, VAR, IDENT,
        PLUS, MINUS, STAR, SLASH, PERCENT,
        EQ, NEQ, LT, LTE, GT, GTE,
        AND, OR, NOT,
        LPAREN, RPAREN, COMMA,
        EOF
    }

    private data class Token(val type: TokenType, val raw: String)

    private class ParseException(message: String) : Exception(message)

    private fun tokenize(input: String): List<Token> {
        val tokens = mutableListOf<Token>()
        var i = 0
        val n = input.length
        while (i < n) {
            val c = input[i]
            when {
                c.isWhitespace() -> i++
                c == '(' -> { tokens.add(Token(TokenType.LPAREN, "(")); i++ }
                c == ')' -> { tokens.add(Token(TokenType.RPAREN, ")")); i++ }
                c == ',' -> { tokens.add(Token(TokenType.COMMA, ",")); i++ }
                c == '+' -> { tokens.add(Token(TokenType.PLUS, "+")); i++ }
                c == '-' -> { tokens.add(Token(TokenType.MINUS, "-")); i++ }
                c == '*' -> { tokens.add(Token(TokenType.STAR, "*")); i++ }
                c == '/' -> { tokens.add(Token(TokenType.SLASH, "/")); i++ }
                c == '%' -> { tokens.add(Token(TokenType.PERCENT, "%")); i++ }
                c == '=' -> {
                    if (i + 1 < n && input[i + 1] == '=') {
                        tokens.add(Token(TokenType.EQ, "==")); i += 2
                    } else {
                        throw ParseException("Unexpected '=' (expected '==') at index $i")
                    }
                }
                c == '!' -> {
                    if (i + 1 < n && input[i + 1] == '=') {
                        tokens.add(Token(TokenType.NEQ, "!=")); i += 2
                    } else {
                        tokens.add(Token(TokenType.NOT, "!")); i++
                    }
                }
                c == '<' -> {
                    if (i + 1 < n && input[i + 1] == '=') {
                        tokens.add(Token(TokenType.LTE, "<=")); i += 2
                    } else {
                        tokens.add(Token(TokenType.LT, "<")); i++
                    }
                }
                c == '>' -> {
                    if (i + 1 < n && input[i + 1] == '=') {
                        tokens.add(Token(TokenType.GTE, ">=")); i += 2
                    } else {
                        tokens.add(Token(TokenType.GT, ">")); i++
                    }
                }
                c == '&' && i + 1 < n && input[i + 1] == '&' -> {
                    tokens.add(Token(TokenType.AND, "&&")); i += 2
                }
                c == '|' && i + 1 < n && input[i + 1] == '|' -> {
                    tokens.add(Token(TokenType.OR, "||")); i += 2
                }
                c == '$' -> {
                    if (i + 1 < n && input[i + 1] == '(') {
                        val close = input.indexOf(')', i + 2)
                        if (close == -1) throw ParseException("Unterminated variable reference at index $i")
                        val name = input.substring(i + 2, close).trim()
                        if (name.isEmpty()) throw ParseException("Empty variable reference at index $i")
                        tokens.add(Token(TokenType.VAR, name))
                        i = close + 1
                    } else {
                        throw ParseException("Malformed variable reference at index $i (expected '\$(name)')")
                    }
                }
                c == '"' || c == '\'' -> {
                    val quote = c
                    val sb = StringBuilder()
                    i++
                    var closed = false
                    while (i < n) {
                        val sc = input[i]
                        if (sc == '\\' && i + 1 < n) {
                            when (val esc = input[i + 1]) {
                                'n' -> sb.append('\n')
                                'r' -> sb.append('\r')
                                't' -> sb.append('\t')
                                else -> sb.append(esc)
                            }
                            i += 2
                        } else if (sc == quote) {
                            closed = true
                            i++
                            break
                        } else {
                            sb.append(sc)
                            i++
                        }
                    }
                    if (!closed) throw ParseException("Unterminated string literal")
                    tokens.add(Token(TokenType.STRING, sb.toString()))
                }
                c.isDigit() || (c == '.' && i + 1 < n && input[i + 1].isDigit()) -> {
                    val start = i
                    var seenDot = false
                    while (i < n && (input[i].isDigit() || (input[i] == '.' && !seenDot))) {
                        if (input[i] == '.') seenDot = true
                        i++
                    }
                    tokens.add(Token(TokenType.NUMBER, input.substring(start, i)))
                }
                c.isLetter() || c == '_' -> {
                    val start = i
                    while (i < n && (input[i].isLetterOrDigit() || input[i] == '_')) i++
                    val word = input.substring(start, i)
                    when (word.lowercase()) {
                        "and" -> tokens.add(Token(TokenType.AND, word))
                        "or" -> tokens.add(Token(TokenType.OR, word))
                        "not" -> tokens.add(Token(TokenType.NOT, word))
                        else -> tokens.add(Token(TokenType.IDENT, word))
                    }
                }
                else -> throw ParseException("Unexpected character '$c' at index $i")
            }
        }
        tokens.add(Token(TokenType.EOF, ""))
        return tokens
    }

    // ------------------------------------------------------------------
    // AST & Recursive-Descent Parser
    // ------------------------------------------------------------------

    private sealed interface Expr {
        data class Literal(val value: PathwayValue) : Expr
        data class VarRef(val name: String) : Expr
        data class Unary(val op: TokenType, val operand: Expr) : Expr
        data class Binary(val op: TokenType, val left: Expr, val right: Expr) : Expr
        data class Call(val name: String, val args: List<Expr>) : Expr
    }

    private class Parser(private val tokens: List<Token>) {
        private var pos = 0

        fun peek(): Token = tokens[pos]
        fun isAtEnd(): Boolean = peek().type == TokenType.EOF
        private fun advance(): Token = tokens[pos++]
        private fun match(vararg types: TokenType): Token? {
            if (peek().type in types) return advance()
            return null
        }

        private fun expect(type: TokenType, msg: String): Token {
            if (peek().type == type) return advance()
            throw ParseException(msg)
        }

        fun parseExpression(): Expr = parseOr()

        private fun parseOr(): Expr {
            var left = parseAnd()
            while (match(TokenType.OR) != null) {
                left = Expr.Binary(TokenType.OR, left, parseAnd())
            }
            return left
        }

        private fun parseAnd(): Expr {
            var left = parseEquality()
            while (match(TokenType.AND) != null) {
                left = Expr.Binary(TokenType.AND, left, parseEquality())
            }
            return left
        }

        private fun parseEquality(): Expr {
            var left = parseComparison()
            while (true) {
                val op = match(TokenType.EQ, TokenType.NEQ) ?: break
                left = Expr.Binary(op.type, left, parseComparison())
            }
            return left
        }

        private fun parseComparison(): Expr {
            var left = parseAdditive()
            while (true) {
                val op = match(TokenType.LT, TokenType.LTE, TokenType.GT, TokenType.GTE) ?: break
                left = Expr.Binary(op.type, left, parseAdditive())
            }
            return left
        }

        private fun parseAdditive(): Expr {
            var left = parseMultiplicative()
            while (true) {
                val op = match(TokenType.PLUS, TokenType.MINUS) ?: break
                left = Expr.Binary(op.type, left, parseMultiplicative())
            }
            return left
        }

        private fun parseMultiplicative(): Expr {
            var left = parseUnary()
            while (true) {
                val op = match(TokenType.STAR, TokenType.SLASH, TokenType.PERCENT) ?: break
                left = Expr.Binary(op.type, left, parseUnary())
            }
            return left
        }

        private fun parseUnary(): Expr {
            val op = match(TokenType.PLUS, TokenType.MINUS, TokenType.NOT)
            if (op != null) {
                return Expr.Unary(op.type, parseUnary())
            }
            return parsePrimary()
        }

        private fun parsePrimary(): Expr {
            val tok = peek()
            return when (tok.type) {
                TokenType.NUMBER -> {
                    advance()
                    val value = tok.raw.toDoubleOrNull()
                        ?: throw ParseException("Invalid number '${tok.raw}'")
                    Expr.Literal(PathwayValue.NumberValue(value))
                }
                TokenType.STRING -> {
                    advance()
                    Expr.Literal(PathwayValue.StringValue(tok.raw))
                }
                TokenType.VAR -> {
                    advance()
                    Expr.VarRef(tok.raw)
                }
                TokenType.IDENT -> {
                    advance()
                    when {
                        peek().type == TokenType.LPAREN -> {
                            advance() // consume '('
                            val args = mutableListOf<Expr>()
                            if (peek().type != TokenType.RPAREN) {
                                do {
                                    args.add(parseExpression())
                                } while (match(TokenType.COMMA) != null)
                            }
                            expect(TokenType.RPAREN, "Expected ')' after arguments to ${tok.raw}")
                            Expr.Call(tok.raw, args)
                        }
                        tok.raw.equals("true", ignoreCase = true) -> Expr.Literal(PathwayValue.BooleanValue(true))
                        tok.raw.equals("false", ignoreCase = true) -> Expr.Literal(PathwayValue.BooleanValue(false))
                        else -> throw ParseException("Unknown identifier '${tok.raw}'")
                    }
                }
                TokenType.LPAREN -> {
                    advance()
                    val inner = parseExpression()
                    expect(TokenType.RPAREN, "Expected ')'")
                    inner
                }
                else -> throw ParseException("Unexpected token '${tok.raw}'")
            }
        }
    }

    // ------------------------------------------------------------------
    // Evaluator
    // ------------------------------------------------------------------

    private fun evalNode(expr: Expr, variables: Map<String, PathwayValue>): PathwayValue? = when (expr) {
        is Expr.Literal -> {
            // 35 calculator function assignments (PE 120060/120061/120066, Lab 126698, CRC 120417)
            // embed `$(...)` inside string literals; expand them at assignment time so plain-text exports don't leak raw tokens.
            val v = expr.value
            if (v is PathwayValue.StringValue && v.value.contains("$(")) {
                PathwayValue.StringValue(interpolateVariables(v.value, variables, unsetFallback = ""))
            } else {
                v
            }
        }
        is Expr.VarRef -> variables[expr.name]
        is Expr.Unary -> {
            val v = evalNode(expr.operand, variables)
            when (expr.op) {
                TokenType.NOT -> PathwayValue.BooleanValue(!(v?.asBoolean() ?: false))
                TokenType.MINUS -> v?.asNumberOrNull()?.let { PathwayValue.NumberValue(-it) }
                TokenType.PLUS -> v?.asNumberOrNull()?.let { PathwayValue.NumberValue(it) }
                else -> null
            }
        }
        is Expr.Binary -> evalBinary(expr, variables)
        is Expr.Call -> evalCall(expr, variables)
    }

    private fun evalBinary(expr: Expr.Binary, variables: Map<String, PathwayValue>): PathwayValue? {
        return when (expr.op) {
            TokenType.AND -> {
                val left = evalNode(expr.left, variables)?.asBoolean() ?: false
                if (!left) return PathwayValue.BooleanValue(false)
                PathwayValue.BooleanValue(evalNode(expr.right, variables)?.asBoolean() ?: false)
            }
            TokenType.OR -> {
                val left = evalNode(expr.left, variables)?.asBoolean() ?: false
                if (left) return PathwayValue.BooleanValue(true)
                PathwayValue.BooleanValue(evalNode(expr.right, variables)?.asBoolean() ?: false)
            }
            TokenType.EQ -> PathwayValue.BooleanValue(valuesEqual(evalNode(expr.left, variables), evalNode(expr.right, variables)))
            TokenType.NEQ -> PathwayValue.BooleanValue(!valuesEqual(evalNode(expr.left, variables), evalNode(expr.right, variables)))
            TokenType.LT, TokenType.LTE, TokenType.GT, TokenType.GTE -> {
                val l = evalNode(expr.left, variables)?.asNumberOrNull() ?: return PathwayValue.BooleanValue(false)
                val r = evalNode(expr.right, variables)?.asNumberOrNull() ?: return PathwayValue.BooleanValue(false)
                val res = when (expr.op) {
                    TokenType.LT -> l < r - EPS
                    TokenType.LTE -> l <= r + EPS
                    TokenType.GT -> l > r + EPS
                    TokenType.GTE -> l >= r - EPS
                }
                PathwayValue.BooleanValue(res)
            }
            TokenType.PLUS, TokenType.MINUS, TokenType.STAR, TokenType.SLASH, TokenType.PERCENT -> {
                val lv = evalNode(expr.left, variables)
                val rv = evalNode(expr.right, variables)
                val l = lv?.asNumberOrNull()
                val r = rv?.asNumberOrNull()
                if (expr.op == TokenType.PLUS && (l == null || r == null) && (lv is PathwayValue.StringValue || rv is PathwayValue.StringValue)) {
                    return PathwayValue.StringValue((lv?.asDisplayString().orEmpty()) + (rv?.asDisplayString().orEmpty()))
                }
                if (l == null || r == null) return null
                val res = when (expr.op) {
                    TokenType.PLUS -> l + r
                    TokenType.MINUS -> l - r
                    TokenType.STAR -> l * r
                    TokenType.SLASH -> if (abs(r) < 1e-15) return null else l / r
                    TokenType.PERCENT -> if (abs(r) < 1e-15) return null else l % r
                }
                if (res.isFinite()) PathwayValue.NumberValue(res) else null
            }
            else -> null
        }
    }

    private fun evalCall(expr: Expr.Call, variables: Map<String, PathwayValue>): PathwayValue? {
        val args = expr.args.map { evalNode(it, variables) }
        return when (expr.name) {
            "round" -> {
                val value = args.getOrNull(0)?.asNumberOrNull() ?: return null
                val decimals = (args.getOrNull(1)?.asNumberOrNull() ?: 0.0).toInt().coerceIn(0, 10)
                val rounded = roundHalfAwayFromZero(value, decimals)
                if (rounded.isFinite()) PathwayValue.NumberValue(rounded) else null
            }
            "tfFormat" -> {
                val value = args.getOrNull(0)?.asNumberOrNull() ?: return null
                val decimals = (args.getOrNull(1)?.asNumberOrNull() ?: 1.0).toInt().coerceIn(0, 10)
                PathwayValue.StringValue(formatFixedDecimals(value, decimals))
            }
            "exp" -> {
                val value = args.getOrNull(0)?.asNumberOrNull() ?: return null
                val res = exp(value)
                if (res.isFinite()) PathwayValue.NumberValue(res) else null
            }
            "smallerEq" -> {
                val a = args.getOrNull(0)?.asNumberOrNull() ?: return PathwayValue.BooleanValue(false)
                val b = args.getOrNull(1)?.asNumberOrNull() ?: return PathwayValue.BooleanValue(false)
                PathwayValue.BooleanValue(a <= b + EPS)
            }
            else -> throw ParseException("Unsupported function '${expr.name}'")
        }
    }

    private fun valuesEqual(a: PathwayValue?, b: PathwayValue?): Boolean {
        if (a == null || b == null) return false
        if (a is PathwayValue.BooleanValue && b is PathwayValue.BooleanValue) return a.value == b.value
        val na = a.asNumberOrNull()
        val nb = b.asNumberOrNull()
        if (na != null && nb != null) {
            return abs(na - nb) < EPS
        }
        return a.asDisplayString() == b.asDisplayString()
    }
}

private val namedEntities = mapOf(
    "lt" to "<",
    "gt" to ">",
    "amp" to "&",
    "quot" to "\"",
    "apos" to "'",
    "nbsp" to " ",
    "thinsp" to "\u2009",
    "rsquo" to "’",
    "lsquo" to "‘",
    "rdquo" to "”",
    "ldquo" to "“",
    "ndash" to "–",
    "mdash" to "—",
    "ge" to "≥",
    "le" to "≤",
    "times" to "×",
    "divide" to "÷",
    "plusmn" to "±",
    "deg" to "°",
    "micro" to "µ",
    "mu" to "μ",
    "alpha" to "α",
    "beta" to "β",
    "gamma" to "γ",
    "delta" to "δ",
    "Delta" to "Δ",
    "iuml" to "ï",
    "para" to "¶",
    "zwj" to "\u200D",
    "zwnj" to "\u200C",
    "hellip" to "…",
    "copy" to "©",
    "reg" to "®",
    "trade" to "™",
    "bull" to "•",
    "middot" to "·"
)

private val entityRegex = Regex("""&(#x[0-9a-fA-F]+|#[0-9]+|[a-zA-Z]+);""")

fun decodeHtmlEntities(input: String): String {
    if (!input.contains('&')) return input
    return entityRegex.replace(input) { match ->
        val token = match.groupValues[1]
        when {
            token.startsWith("#x", ignoreCase = true) -> {
                val code = token.substring(2).toIntOrNull(16) ?: return@replace match.value
                codePointToString(code) ?: match.value
            }
            token.startsWith("#") -> {
                val code = token.substring(1).toIntOrNull() ?: return@replace match.value
                codePointToString(code) ?: match.value
            }
            else -> namedEntities[token] ?: namedEntities[token.lowercase()] ?: match.value
        }
    }
}

private fun codePointToString(code: Int): String? = when {
    code in 32..0xFFFF && code !in 0xD800..0xDFFF -> code.toChar().toString()
    code in 0x10000..0x10FFFF -> {
        val u = code - 0x10000
        val high = (0xD800 + (u shr 10)).toChar()
        val low = (0xDC00 + (u and 0x3FF)).toChar()
        "$high$low"
    }
    else -> null
}
