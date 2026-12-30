package com.seanimekit

/**
 * Lightweight, token-aware TypeScript-to-JavaScript type stripper for Seanime `.ts` providers
 * (such as `cubari.ts`) so they can execute inside QuickJS without a Node/esbuild toolchain.
 */
object TypeScriptStripper {

    /**
     * Strips TypeScript-only syntax (type/interface declarations, parameter/variable/return
     * type annotations, generic type arguments, `as Type` assertions, and class member
     * modifiers) while preserving strings, template literals, and comments.
     */
    fun strip(source: String): String {
        val tokens = tokenize(source)
        val out = StringBuilder(source.length)
        var i = 0

        fun peekSignificant(from: Int): Int {
            var idx = from
            while (idx < tokens.size && (tokens[idx].kind == Kind.WS || tokens[idx].kind == Kind.COMMENT)) {
                idx++
            }
            return idx
        }

        fun prevSignificant(from: Int): Int {
            var idx = from
            while (idx >= 0 && (tokens[idx].kind == Kind.WS || tokens[idx].kind == Kind.COMMENT)) {
                idx--
            }
            return idx
        }

        while (i < tokens.size) {
            val tok = tokens[i]

            // 0. Strip `export` modifier on declarations (`export interface`, `export enum`, `export type`, `export class`, etc.)
            if (tok.kind == Kind.IDENT && tok.text == "export") {
                val prevIdx = prevSignificant(i - 1)
                val atStmtStart = prevIdx < 0 || tokens[prevIdx].text in setOf(";", "{", "}", "\n") ||
                    tokens[prevIdx].kind == Kind.NEWLINE
                val nextIdx = peekSignificant(i + 1)
                if (atStmtStart && nextIdx < tokens.size && tokens[nextIdx].text in setOf(
                        "interface", "type", "declare", "enum", "class", "function", "async", "const", "let", "var", "abstract"
                    )
                ) {
                    i = nextIdx
                    continue
                }
            }

            // 1. Strip top-level `interface Foo { ... }` or `type Foo = ...;` or `declare ...`
            if (tok.kind == Kind.IDENT && (tok.text == "interface" || tok.text == "type" || tok.text == "declare")) {
                var prevIdx = prevSignificant(i - 1)
                if (prevIdx >= 0 && tokens[prevIdx].kind == Kind.IDENT && tokens[prevIdx].text == "export") {
                    prevIdx = prevSignificant(prevIdx - 1)
                }
                val atStmtStart = prevIdx < 0 || tokens[prevIdx].text in setOf(";", "{", "}", "\n") ||
                    tokens[prevIdx].kind == Kind.NEWLINE
                if (atStmtStart && tok.text == "interface") {
                    i = skipInterfaceOrClassBlock(tokens, i)
                    continue
                }
                if (atStmtStart && tok.text == "type") {
                    val nextIdx = peekSignificant(i + 1)
                    if (nextIdx < tokens.size && tokens[nextIdx].kind == Kind.IDENT) {
                        val afterName = skipAngleBlockIfPresent(tokens, nextIdx + 1)
                        val eqIdx = peekSignificant(afterName)
                        if (eqIdx < tokens.size && tokens[eqIdx].text == "=") {
                            i = skipTypeAlias(tokens, eqIdx + 1)
                            continue
                        }
                    }
                }
                if (atStmtStart && tok.text == "declare") {
                    i = skipTypeAlias(tokens, i + 1)
                    continue
                }
            }

            // 1b. Convert `enum Foo { A = 1, B = "x", C }` to `const Foo = { A: 1, B: "x", C: 2 };`
            if (tok.kind == Kind.IDENT && tok.text == "enum") {
                var prevIdx = prevSignificant(i - 1)
                if (prevIdx >= 0 && tokens[prevIdx].kind == Kind.IDENT && tokens[prevIdx].text == "export") {
                    prevIdx = prevSignificant(prevIdx - 1)
                }
                val atStmtStart = prevIdx < 0 || tokens[prevIdx].text in setOf(";", "{", "}", "\n") ||
                    tokens[prevIdx].kind == Kind.NEWLINE
                val nameIdx = peekSignificant(i + 1)
                if (atStmtStart && nameIdx < tokens.size && tokens[nameIdx].kind == Kind.IDENT) {
                    val braceIdx = peekSignificant(nameIdx + 1)
                    if (braceIdx < tokens.size && tokens[braceIdx].text == "{") {
                        i = emitEnumAsObject(tokens, nameIdx, braceIdx, out)
                        continue
                    }
                }
            }

            // 2. Strip `implements Foo, Bar` on class declarations
            if (tok.kind == Kind.IDENT && tok.text == "implements") {
                val prevIdx = prevSignificant(i - 1)
                if (prevIdx >= 0 && tokens[prevIdx].kind == Kind.IDENT) {
                    while (i < tokens.size && tokens[i].text != "{") {
                        i++
                    }
                    continue
                }
            }

            // 3. Strip class member visibility/readonly modifiers: `private`, `public`, `protected`, `readonly`
            // (keep `static` as it is valid JS)
            if (tok.kind == Kind.IDENT && tok.text in setOf("private", "public", "protected", "readonly")) {
                val nextIdx = peekSignificant(i + 1)
                if (nextIdx < tokens.size && tokens[nextIdx].kind == Kind.IDENT) {
                    i = nextIdx
                    continue
                }
            }

            // 4. Strip `as Type` assertions
            if (tok.kind == Kind.IDENT && tok.text == "as") {
                val prevIdx = prevSignificant(i - 1)
                val prevIsExprEnd = prevIdx >= 0 && (
                    tokens[prevIdx].kind in setOf(Kind.IDENT, Kind.STRING, Kind.NUMBER) ||
                        tokens[prevIdx].text in setOf(")", "]", "}")
                    )
                val nextIdx = peekSignificant(i + 1)
                val nextIsTypeStart = nextIdx < tokens.size && (
                    tokens[nextIdx].kind == Kind.IDENT || tokens[nextIdx].text in setOf("{", "(", "[")
                    )
                if (prevIsExprEnd && nextIsTypeStart) {
                    i = skipTypeExpression(tokens, nextIdx, stopOnAssign = false)
                    continue
                }
            }

            // 5. Strip optional parameter/property `?` before `:` or `,` or `)`
            if (tok.kind == Kind.PUNCT && tok.text == "?") {
                val prevIdx = prevSignificant(i - 1)
                val nextIdx = peekSignificant(i + 1)
                val isOptionalParamOrProp = prevIdx >= 0 && tokens[prevIdx].kind == Kind.IDENT &&
                    nextIdx < tokens.size && tokens[nextIdx].text in setOf(":", ",", ")")
                if (isOptionalParamOrProp) {
                    i++
                    continue
                }
            }

            // 5b. Strip TypeScript non-null assertion `expr!` (after IDENT, `)`, `]`, and not `!=`)
            if (tok.kind == Kind.PUNCT && tok.text == "!") {
                val prevIdx = prevSignificant(i - 1)
                val nextTok = tokens.getOrNull(i + 1)
                val isNotEquals = nextTok?.text == "="
                val prevIsExprEnd = prevIdx >= 0 && (
                    tokens[prevIdx].kind == Kind.IDENT || tokens[prevIdx].text in setOf(")", "]")
                    ) && tokens[prevIdx].text !in setOf("return", "throw", "typeof", "void", "delete", "await", "yield", "case", "in", "of", "else")
                if (!isNotEquals && prevIsExprEnd) {
                    i++
                    continue
                }
            }

            // 6. Strip `: Type` annotations (variables, parameters, return types)
            if (tok.kind == Kind.PUNCT && tok.text == ":") {
                if (!hasUnclosedTernaryQuestion(tokens, i)) {
                    var prevIdx = prevSignificant(i - 1)
                    if (prevIdx >= 0 && tokens[prevIdx].text == "?") {
                        // Optional parameter/property `name?: Type` — step back to `name`
                        prevIdx = prevSignificant(prevIdx - 1)
                    }
                    if (prevIdx >= 0) {
                        val prevTok = tokens[prevIdx]
                        val isReturnType = prevTok.text == ")" && isReturnTypeContext(tokens, prevIdx, i)
                        val isVarOrParamType = (prevTok.kind == Kind.IDENT && isVarOrParamContext(tokens, prevIdx)) ||
                            (prevTok.text in setOf("}", "]") && isDestructuredVarOrParamContext(tokens, prevIdx))
                        if (isReturnType || isVarOrParamType) {
                            i = skipTypeExpression(tokens, i + 1, stopOnAssign = true)
                            continue
                        }
                    }
                }
            }

            // 7. Strip generic `<T, U>` on function/method/constructor calls or declarations,
            //    and angle-bracket type assertions `<Type>expr`
            if (tok.kind == Kind.PUNCT && tok.text == "<") {
                val prevIdx = prevSignificant(i - 1)
                val nextIdx = peekSignificant(i + 1)
                val looksLikeGeneric = prevIdx >= 0 &&
                    (tokens[prevIdx].kind == Kind.IDENT || tokens[prevIdx].text == ")") &&
                    nextIdx < tokens.size &&
                    (tokens[nextIdx].kind == Kind.IDENT || tokens[nextIdx].text in setOf("{", "(", "["))
                if (looksLikeGeneric) {
                    val endGeneric = findMatchingAngle(tokens, i)
                    if (endGeneric != -1) {
                        val afterGeneric = peekSignificant(endGeneric + 1)
                        if (afterGeneric < tokens.size && tokens[afterGeneric].text in setOf("(", "{", "implements", "extends")) {
                            i = endGeneric + 1
                            continue
                        }
                    }
                }
                val prevAllowsAngleCast = prevIdx < 0 ||
                    tokens[prevIdx].kind == Kind.NEWLINE ||
                    tokens[prevIdx].text in setOf("return", "=", "(", "[", ",", ":", "?", "!", "&&", "||", "throw", "yield", "await", ";", "{") ||
                    (tokens[prevIdx].text == ">" && prevIdx > 0 && tokens[prevIdx - 1].text == "=")
                val nextIsTypeStart = nextIdx < tokens.size &&
                    (tokens[nextIdx].kind == Kind.IDENT || tokens[nextIdx].text in setOf("{", "(", "["))
                if (prevAllowsAngleCast && nextIsTypeStart) {
                    val endGeneric = findMatchingAngle(tokens, i)
                    if (endGeneric != -1) {
                        val afterGeneric = peekSignificant(endGeneric + 1)
                        if (afterGeneric < tokens.size && (
                                tokens[afterGeneric].kind in setOf(Kind.IDENT, Kind.NUMBER, Kind.STRING, Kind.REGEX) ||
                                    tokens[afterGeneric].text in setOf("{", "[", "(", "!", "-", "+", ".")
                                )
                        ) {
                            i = endGeneric + 1
                            continue
                        }
                    }
                }
            }

            if (tok.kind == Kind.STRING && tok.text.startsWith("`") && tok.text.contains("\${")) {
                out.append(stripTemplateLiteral(tok.text))
            } else {
                out.append(tok.text)
            }
            i++
        }

        return out.toString()
    }

    private fun hasUnclosedTernaryQuestion(tokens: List<Token>, colonIdx: Int): Boolean {
        var paren = 0
        var brace = 0
        var bracket = 0
        var closedTernaries = 0
        var scan = colonIdx - 1
        while (scan >= 0) {
            val t = tokens[scan]
            when (t.text) {
                ")" -> paren++
                "(" -> if (paren > 0) paren-- else return false
                "}" -> brace++
                "{" -> if (brace > 0) brace-- else return false
                "]" -> bracket++
                "[" -> if (bracket > 0) bracket-- else return false
                ";" -> if (paren == 0 && brace == 0 && bracket == 0) return false
                ":" -> if (paren == 0 && brace == 0 && bracket == 0) {
                    closedTernaries++
                }
                "?" -> if (paren == 0 && brace == 0 && bracket == 0) {
                    val nextSig = (scan + 1 until colonIdx).firstOrNull {
                        tokens[it].kind != Kind.WS && tokens[it].kind != Kind.COMMENT
                    }
                    if (nextSig != null) {
                        if (closedTernaries > 0) closedTernaries-- else return true
                    }
                }
            }
            if (paren == 0 && brace == 0 && bracket == 0 &&
                t.kind == Kind.IDENT && t.text in setOf("let", "const", "var", "return")
            ) {
                return false
            }
            scan--
        }
        return false
    }

    private fun isInsideVarDeclaration(tokens: List<Token>, fromIdx: Int): Boolean {
        var paren = 0
        var brace = 0
        var bracket = 0
        var scan = fromIdx
        while (scan >= 0) {
            val t = tokens[scan]
            when (t.text) {
                ")" -> paren++
                "(" -> if (paren > 0) paren-- else return false
                "}" -> brace++
                "{" -> if (brace > 0) brace-- else return false
                "]" -> bracket++
                "[" -> if (bracket > 0) bracket-- else return false
                ";" -> if (paren == 0 && brace == 0 && bracket == 0) return false
            }
            if (paren == 0 && brace == 0 && bracket == 0) {
                if (t.kind == Kind.NEWLINE) return false
                if (t.kind == Kind.IDENT && t.text in setOf("let", "const", "var")) return true
            }
            scan--
        }
        return false
    }

    private fun isDestructuredVarOrParamContext(tokens: List<Token>, closeIdx: Int): Boolean {
        val openChar = if (tokens[closeIdx].text == "}") "{" else "["
        val closeChar = tokens[closeIdx].text
        var depth = 0
        var openIdx = closeIdx
        while (openIdx >= 0) {
            when (tokens[openIdx].text) {
                closeChar -> depth++
                openChar -> {
                    depth--
                    if (depth == 0) break
                }
            }
            openIdx--
        }
        if (openIdx <= 0) return false
        var prev = openIdx - 1
        while (prev >= 0 && (tokens[prev].kind == Kind.WS || tokens[prev].kind == Kind.COMMENT)) {
            prev--
        }
        if (prev < 0) return false
        val before = tokens[prev]
        if (before.text in setOf("let", "const", "var", "(")) return true
        if (before.text == ",") return isInsideParenList(tokens, prev - 1)
        return false
    }

    private fun isReturnTypeContext(tokens: List<Token>, closeParenIdx: Int, colonIdx: Int): Boolean {
        // A `): Type` return type must be followed by `{` (function/method body) or `=>` (arrow function)
        val afterType = skipTypeExpression(tokens, colonIdx + 1, stopOnAssign = true)
        var next = afterType
        while (next < tokens.size && (tokens[next].kind == Kind.WS || tokens[next].kind == Kind.COMMENT)) {
            next++
        }
        if (next >= tokens.size) return false
        val t = tokens[next].text
        if (t == "{") return true
        if (t == "=" && next + 1 < tokens.size && tokens[next + 1].text == ">") return true
        return false
    }

    private fun isVarOrParamContext(tokens: List<Token>, identIdx: Int): Boolean {
        if (tokens[identIdx].text in setOf(
                "default", "case", "return", "throw", "else", "do", "try",
                "catch", "finally", "break", "continue", "switch", "if", "for", "while"
            )
        ) {
            return false
        }
        var idx = identIdx - 1
        while (idx >= 0 && (tokens[idx].kind == Kind.WS || tokens[idx].kind == Kind.COMMENT)) {
            idx--
        }
        if (idx >= 2 && tokens[idx].text == "." && tokens[idx - 1].text == "." && tokens[idx - 2].text == ".") {
            idx -= 3
            while (idx >= 0 && (tokens[idx].kind == Kind.WS || tokens[idx].kind == Kind.COMMENT)) {
                idx--
            }
        }
        if (idx < 0) return false
        val before = tokens[idx]
        if (before.text in setOf("let", "const", "var", "private", "public", "protected", "readonly", "static")) return true
        if (before.text == "(") return true
        if (before.text == ",") {
            return isInsideParenList(tokens, idx - 1) || isInsideVarDeclaration(tokens, idx - 1)
        }
        if (before.kind == Kind.NEWLINE || before.text == ";") {
            // Look past newlines/whitespace to see what actually precedes this line
            var realPrev = idx
            while (realPrev >= 0 && (tokens[realPrev].kind == Kind.NEWLINE || tokens[realPrev].kind == Kind.WS || tokens[realPrev].kind == Kind.COMMENT)) {
                realPrev--
            }
            if (realPrev >= 0 && tokens[realPrev].text == "(") {
                return true
            }
            if (realPrev >= 0 && tokens[realPrev].text == ",") {
                return isInsideParenList(tokens, realPrev - 1)
            }
            // Class field like `cache: Map<string, any>;` (must have standalone `=` or `;` before `,` or `}`)
            var scan = identIdx + 1
            var angle = 0
            var paren = 0
            var brace = 0
            while (scan < tokens.size) {
                val t = tokens[scan].text
                when (t) {
                    "<" -> angle++
                    ">" -> if (angle > 0) angle--
                    "(" -> paren++
                    ")" -> if (paren > 0) paren-- else return false
                    "{" -> brace++
                    "}" -> if (brace > 0) brace-- else return false
                    "=" -> if (angle == 0 && paren == 0 && brace == 0) {
                        val prevCh = tokens.getOrNull(scan - 1)?.text
                        val nextCh = tokens.getOrNull(scan + 1)?.text
                        val isStandaloneAssign = prevCh !in setOf("=", "!", "<", ">") && nextCh !in setOf("=", ">")
                        if (isStandaloneAssign) return true
                    }
                    ";" -> if (angle == 0 && paren == 0 && brace == 0) return true
                    "," -> if (angle == 0 && paren == 0 && brace == 0) return false
                }
                scan++
            }
        }
        return false
    }

    private fun isInsideParenList(tokens: List<Token>, fromIdx: Int): Boolean {
        var paren = 0
        var brace = 0
        var bracket = 0
        var scan = fromIdx
        while (scan >= 0) {
            when (tokens[scan].text) {
                ")" -> paren++
                "(" -> if (paren > 0) paren-- else return true
                "}" -> brace++
                "{" -> if (brace > 0) brace-- else return false
                "]" -> bracket++
                "[" -> if (bracket > 0) bracket-- else return false
            }
            scan--
        }
        return false
    }

    private fun skipInterfaceOrClassBlock(tokens: List<Token>, start: Int): Int {
        var i = start
        var braceDepth = 0
        var sawBrace = false
        while (i < tokens.size) {
            val t = tokens[i].text
            if (t == "{") {
                braceDepth++
                sawBrace = true
            } else if (t == "}") {
                braceDepth--
                if (sawBrace && braceDepth <= 0) {
                    return i + 1
                }
            }
            i++
        }
        return i
    }

    private fun skipTypeAlias(tokens: List<Token>, start: Int): Int {
        var i = start
        var brace = 0
        var paren = 0
        var bracket = 0
        var angle = 0
        while (i < tokens.size) {
            val tok = tokens[i]
            when (tok.text) {
                "{" -> brace++
                "}" -> if (brace > 0) brace--
                "(" -> paren++
                ")" -> if (paren > 0) paren--
                "[" -> bracket++
                "]" -> if (bracket > 0) bracket--
                "<" -> angle++
                ">" -> if (angle > 0) angle--
                ";" -> if (brace == 0 && paren == 0 && bracket == 0 && angle == 0) return i + 1
            }
            if (tok.kind == Kind.NEWLINE && brace == 0 && paren == 0 && bracket == 0 && angle == 0) {
                // Continue if next line starts with `|` or `&`
                var next = i + 1
                while (next < tokens.size && tokens[next].kind == Kind.WS) next++
                if (next < tokens.size && tokens[next].text !in setOf("|", "&")) {
                    return i + 1
                }
            }
            i++
        }
        return i
    }

    private fun skipAngleBlockIfPresent(tokens: List<Token>, start: Int): Int {
        var i = start
        while (i < tokens.size && tokens[i].kind == Kind.WS) i++
        if (i < tokens.size && tokens[i].text == "<") {
            val end = findMatchingAngle(tokens, i)
            if (end != -1) return end + 1
        }
        return start
    }

    private fun findMatchingAngle(tokens: List<Token>, start: Int): Int {
        var depth = 0
        var brace = 0
        var paren = 0
        var bracket = 0
        var i = start
        while (i < tokens.size) {
            val tok = tokens[i]
            if ((tok.kind == Kind.NEWLINE || tok.text == ";") && brace == 0 && paren == 0 && bracket == 0) return -1
            when (tok.text) {
                "{" -> brace++
                "}" -> if (brace > 0) brace-- else return -1
                "(" -> paren++
                ")" -> if (paren > 0) paren-- else return -1
                "[" -> bracket++
                "]" -> if (bracket > 0) bracket-- else return -1
                "<" -> depth++
                ">" -> {
                    if (i > start && tokens[i - 1].text == "=") {
                        if (brace == 0 && paren == 0 && bracket == 0) return -1
                    } else {
                        depth--
                        if (depth == 0) return i
                    }
                }
            }
            i++
        }
        return -1
    }

    private fun skipTypeExpression(tokens: List<Token>, start: Int, stopOnAssign: Boolean): Int {
        var i = start
        var brace = 0
        var paren = 0
        var bracket = 0
        var angle = 0
        while (i < tokens.size) {
            val tok = tokens[i]
            if (tok.kind == Kind.PUNCT || tok.kind == Kind.NEWLINE) {
                if (brace == 0 && paren == 0 && bracket == 0 && angle == 0) {
                    if (tok.text in setOf(",", ")", "]", "}", ";")) return i
                    if (stopOnAssign && tok.text == "=" && (i + 1 >= tokens.size || tokens[i + 1].text != ">")) {
                        return i
                    }
                    if (!stopOnAssign && tok.text in setOf("+", "-", "*", "/", "&&", "||", "===", "!==", "==", "!=", "?", ":")) {
                        return i
                    }
                    if (tok.kind == Kind.NEWLINE) return i
                }
                when (tok.text) {
                    "{" -> {
                        // For return types `): Promise<Foo> {`, `{` starts the function body!
                        if (stopOnAssign && brace == 0 && paren == 0 && bracket == 0 && angle == 0) {
                            // Check if this `{` is after `=>` or part of object type `{ a: string }`
                            var back = i - 1
                            while (back >= start && (tokens[back].kind == Kind.WS || tokens[back].kind == Kind.COMMENT)) back--
                            if (back >= start && tokens[back].text != "is" &&
                                (tokens[back].kind in setOf(Kind.IDENT, Kind.STRING, Kind.NUMBER) ||
                                    tokens[back].text in setOf(">", "]", ")", "}"))
                            ) {
                                return i
                            }
                        }
                        brace++
                    }
                    "}" -> if (brace > 0) brace-- else return i
                    "(" -> paren++
                    ")" -> if (paren > 0) paren-- else return i
                    "[" -> bracket++
                    "]" -> if (bracket > 0) bracket-- else return i
                    "<" -> angle++
                    ">" -> {
                        if (i > 0 && tokens[i - 1].text == "=") {
                            // `=>` arrow in type or arrow function
                            // If the type started with `(`, `=>` is part of a function type `(c: number) => number`, not an arrow body
                            var firstSig = start
                            while (firstSig < tokens.size && (tokens[firstSig].kind == Kind.WS || tokens[firstSig].kind == Kind.COMMENT)) {
                                firstSig++
                            }
                            val isFunctionType = firstSig < tokens.size && tokens[firstSig].text == "("
                            if (!isFunctionType && stopOnAssign && paren == 0 && angle == 0 && brace == 0 && bracket == 0) {
                                var hasTypeTok = false
                                for (k in start until i - 1) {
                                    if (tokens[k].kind == Kind.IDENT) {
                                        hasTypeTok = true
                                        break
                                    }
                                }
                                if (hasTypeTok) return i - 1
                            }
                        } else if (angle > 0) {
                            angle--
                        }
                    }
                }
            }
            i++
        }
        return i
    }

    private enum class Kind {
        IDENT, NUMBER, STRING, REGEX, COMMENT, WS, NEWLINE, PUNCT
    }

    private data class Token(val kind: Kind, val text: String)

    private fun tokenize(src: String): List<Token> {
        val list = ArrayList<Token>()
        var i = 0
        val n = src.length
        while (i < n) {
            val c = src[i]
            when {
                c == '\n' -> {
                    list.add(Token(Kind.NEWLINE, "\n"))
                    i++
                }
                c == '\r' -> i++
                c == ' ' || c == '\t' -> {
                    val start = i
                    while (i < n && (src[i] == ' ' || src[i] == '\t')) i++
                    list.add(Token(Kind.WS, src.substring(start, i)))
                }
                c == '/' && i + 1 < n && src[i + 1] == '/' -> {
                    val start = i
                    while (i < n && src[i] != '\n') i++
                    list.add(Token(Kind.COMMENT, src.substring(start, i)))
                }
                c == '/' && i + 1 < n && src[i + 1] == '*' -> {
                    val start = i
                    i += 2
                    while (i + 1 < n && !(src[i] == '*' && src[i + 1] == '/')) i++
                    i = (i + 2).coerceAtMost(n)
                    list.add(Token(Kind.COMMENT, src.substring(start, i)))
                }
                c == '/' && isRegexStart(list) -> {
                    val start = i
                    i++
                    var inClass = false
                    while (i < n) {
                        val ch = src[i]
                        if (ch == '\\') {
                            i += 2
                            continue
                        }
                        if (ch == '[') {
                            inClass = true
                        } else if (ch == ']' && inClass) {
                            inClass = false
                        } else if (ch == '/' && !inClass) {
                            i++
                            break
                        } else if (ch == '\n') {
                            break
                        }
                        i++
                    }
                    while (i < n && src[i].isLetter()) i++
                    list.add(Token(Kind.REGEX, src.substring(start, i)))
                }
                c == '"' || c == '\'' -> {
                    val quote = c
                    val start = i
                    i++
                    while (i < n) {
                        val ch = src[i]
                        if (ch == '\\') {
                            i += 2
                            continue
                        }
                        if (ch == quote) {
                            i++
                            break
                        }
                        i++
                    }
                    list.add(Token(Kind.STRING, src.substring(start, i)))
                }
                c == '`' -> {
                    val start = i
                    i = scanTemplateLiteralEnd(src, i)
                    list.add(Token(Kind.STRING, src.substring(start, i)))
                }
                c.isLetter() || c == '_' || c == '$' -> {
                    val start = i
                    while (i < n && (src[i].isLetterOrDigit() || src[i] == '_' || src[i] == '$')) i++
                    list.add(Token(Kind.IDENT, src.substring(start, i)))
                }
                c.isDigit() -> {
                    val start = i
                    while (i < n && (src[i].isDigit() || src[i] == '.' || src[i] == 'x' || src[i] == 'X')) i++
                    list.add(Token(Kind.NUMBER, src.substring(start, i)))
                }
                else -> {
                    list.add(Token(Kind.PUNCT, c.toString()))
                    i++
                }
            }
        }
        return list
    }

    private fun emitEnumAsObject(tokens: List<Token>, nameIdx: Int, braceIdx: Int, out: StringBuilder): Int {
        out.append("const ").append(tokens[nameIdx].text).append(" = {")
        var i = braceIdx + 1
        var nextAutoValue = 0
        var expectMemberName = true
        while (i < tokens.size) {
            val tok = tokens[i]
            if (tok.text == "}") {
                out.append("}")
                return i + 1
            }
            if (tok.kind == Kind.WS || tok.kind == Kind.NEWLINE || tok.kind == Kind.COMMENT) {
                out.append(tok.text)
                i++
                continue
            }
            if (tok.text == ",") {
                out.append(",")
                expectMemberName = true
                i++
                continue
            }
            if (expectMemberName && (tok.kind == Kind.IDENT || tok.kind == Kind.STRING)) {
                out.append(tok.text)
                expectMemberName = false
                var next = i + 1
                while (next < tokens.size && (tokens[next].kind == Kind.WS || tokens[next].kind == Kind.COMMENT)) {
                    next++
                }
                if (next < tokens.size && tokens[next].text == "=") {
                    out.append(": ")
                    i = next + 1
                    while (i < tokens.size && (tokens[i].kind == Kind.WS || tokens[i].kind == Kind.COMMENT)) {
                        i++
                    }
                    // Track numeric literal so subsequent uninitialized members auto-increment
                    if (i < tokens.size && tokens[i].kind == Kind.NUMBER) {
                        tokens[i].text.toIntOrNull()?.let { nextAutoValue = it + 1 }
                    }
                    continue
                } else {
                    out.append(": ").append(nextAutoValue++)
                    i++
                    continue
                }
            }
            if (tok.kind == Kind.STRING && tok.text.startsWith("`") && tok.text.contains("\${")) {
                out.append(stripTemplateLiteral(tok.text))
            } else {
                out.append(tok.text)
            }
            i++
        }
        return i
    }

    private fun stripTemplateLiteral(tpl: String): String {
        val out = StringBuilder(tpl.length)
        var i = 0
        val n = tpl.length
        while (i < n) {
            val ch = tpl[i]
            if (ch == '\\' && i + 1 < n) {
                out.append(tpl, i, i + 2)
                i += 2
                continue
            }
            if (ch == '$' && i + 1 < n && tpl[i + 1] == '{') {
                out.append("\${")
                i += 2
                val exprStart = i
                var depth = 1
                while (i < n && depth > 0) {
                    val ec = tpl[i]
                    when {
                        ec == '\\' -> i += 2
                        ec == '"' || ec == '\'' -> {
                            val q = ec
                            i++
                            while (i < n) {
                                if (tpl[i] == '\\') {
                                    i += 2
                                } else if (tpl[i] == q) {
                                    i++
                                    break
                                } else {
                                    i++
                                }
                            }
                        }
                        ec == '`' -> i = scanTemplateLiteralEnd(tpl, i)
                        ec == '/' && i + 1 < n && tpl[i + 1] == '/' -> {
                            while (i < n && tpl[i] != '\n') i++
                        }
                        ec == '/' && i + 1 < n && tpl[i + 1] == '*' -> {
                            i += 2
                            while (i + 1 < n && !(tpl[i] == '*' && tpl[i + 1] == '/')) i++
                            i = (i + 2).coerceAtMost(n)
                        }
                        ec == '{' -> {
                            depth++
                            i++
                        }
                        ec == '}' -> {
                            depth--
                            if (depth == 0) break
                            i++
                        }
                        else -> i++
                    }
                }
                val expr = tpl.substring(exprStart, i)
                out.append(strip(expr))
                if (i < n && tpl[i] == '}') {
                    out.append('}')
                    i++
                }
                continue
            }
            out.append(ch)
            i++
        }
        return out.toString()
    }

    private fun scanTemplateLiteralEnd(src: String, openBacktickIdx: Int): Int {
        var i = openBacktickIdx + 1
        val n = src.length
        while (i < n) {
            val ch = src[i]
            if (ch == '\\') {
                i += 2
                continue
            }
            if (ch == '$' && i + 1 < n && src[i + 1] == '{') {
                i += 2
                var depth = 1
                while (i < n && depth > 0) {
                    val ec = src[i]
                    when {
                        ec == '\\' -> i += 2
                        ec == '"' || ec == '\'' -> {
                            val q = ec
                            i++
                            while (i < n) {
                                if (src[i] == '\\') {
                                    i += 2
                                } else if (src[i] == q) {
                                    i++
                                    break
                                } else {
                                    i++
                                }
                            }
                        }
                        ec == '`' -> i = scanTemplateLiteralEnd(src, i)
                        ec == '/' && i + 1 < n && src[i + 1] == '/' -> {
                            while (i < n && src[i] != '\n') i++
                        }
                        ec == '/' && i + 1 < n && src[i + 1] == '*' -> {
                            i += 2
                            while (i + 1 < n && !(src[i] == '*' && src[i + 1] == '/')) i++
                            i = (i + 2).coerceAtMost(n)
                        }
                        ec == '{' -> {
                            depth++
                            i++
                        }
                        ec == '}' -> {
                            depth--
                            i++
                        }
                        else -> i++
                    }
                }
                continue
            }
            if (ch == '`') {
                return i + 1
            }
            i++
        }
        return n
    }

    private fun isRegexStart(tokens: List<Token>): Boolean {
        var idx = tokens.size - 1
        while (idx >= 0 && (tokens[idx].kind == Kind.WS || tokens[idx].kind == Kind.COMMENT)) {
            idx--
        }
        if (idx < 0) return true
        val prev = tokens[idx]
        if (prev.kind == Kind.NEWLINE) return true
        if (prev.kind == Kind.PUNCT) {
            return prev.text !in setOf(")", "]", "}")
        }
        if (prev.kind == Kind.IDENT) {
            return prev.text in setOf(
                "return", "throw", "case", "in", "of", "typeof", "void",
                "delete", "await", "yield", "else", "do", "new"
            )
        }
        return false
    }
}
