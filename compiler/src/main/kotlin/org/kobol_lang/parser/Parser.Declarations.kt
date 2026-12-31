package org.kobol_lang.parser

import org.kobol_lang.parser.ast.*
import org.kobol_lang.lexer.Token
import org.kobol_lang.lexer.SourcePosition
import org.kobol_lang.lexer.TokenType
import org.kobol_lang.lexer.TokenType.*

internal fun Parser.parseImport(): ImportDecl {
        val p = currentPos()
        expect(IMPORT, "Expected IMPORT")
        // rawValue preserves original case for Java class names: "LocalDate" not "LOCALDATE"
        val parts = mutableListOf(advance().rawValue)
        while (check(DOT)) { advance(); parts.add(advance().rawValue) }
        val versionConstraint = if (check(VERSION)) { advance(); advance().value.trim('"') } else null
        val alias = if (match(AS)) expectIdent("Expected alias") else null
        return ImportDecl(parts.joinToString("."), alias, versionConstraint, p)
    }

    // -------------------------------------------------------------------------
    // Module declaration
    // -------------------------------------------------------------------------

internal fun Parser.parseModuleDecl(): ModuleDecl {
        val p = currentPos()
        expect(MODULE, "Expected MODULE")
        val parts = mutableListOf(expectAnyIdentifier("Expected module name"))
        while (check(DOT)) { advance(); parts.add(expectAnyIdentifier("Expected module part")) }
        val version = if (check(VERSION)) { advance(); advance().value.trim('"') } else null
        expect(COLON, "Expected ':' after module declaration")
        val exports = mutableListOf<ExportDecl>()
        while (!check(END_MODULE) && !check(EOF)) {
            while (check(INDENT) || check(DEDENT) || check(NEWLINE)) advance()
            if (check(END_MODULE) || check(EOF)) break
            if (check(EXPORT)) exports.add(parseExportDecl())
            else break
        }
        if (check(END_MODULE)) advance()
        return ModuleDecl(parts.joinToString("."), version, exports, p)
    }

internal fun Parser.parseExportDecl(): ExportDecl {
        val p = currentPos()
        expect(EXPORT, "Expected EXPORT")
        val kind = when {
            check(PROCEDURE) -> { advance(); "PROCEDURE" }
            check(RECORD)    -> { advance(); "RECORD" }
            check(VARIANT)   -> { advance(); "VARIANT" }
            matchKeywordValue("TYPE") -> "TYPE"
            else -> throw error("Expected PROCEDURE, RECORD, VARIANT, or TYPE after EXPORT")
        }
        val name = expectIdent("Expected name after $kind in EXPORT")
        return ExportDecl(kind, name, p)
    }

    // -------------------------------------------------------------------------
    // Records
    // -------------------------------------------------------------------------

internal fun Parser.parseRecord(): RecordDecl {
        val p = currentPos()
        expect(RECORD, "Expected RECORD")
        val name = expectIdent("Expected record name")
        expect(COLON, "Expected ':' after record name")
        skipWs()
        val fields = mutableListOf<FieldDecl>()
        if (match(INDENT)) {
            while (!check(DEDENT) && !check(EOF) && !check(END_RECORD)) {
                skipWs()
                if (check(DEDENT) || check(EOF) || check(END_RECORD)) break
                fields.add(parseFieldDecl())
                skipWs()
            }
            if (check(DEDENT)) advance()
        }
        if (check(END_RECORD)) advance()
        return RecordDecl(name, fields, p)
    }

internal fun Parser.parseFieldDecl(): FieldDecl {
        val p    = currentPos()
        val name = expectIdent("Expected field name")
        expect(COLON, "Expected ':' after field name")
        val type = parseTypeSpec()
        skipWs()
        val conditions = mutableListOf<ConditionDecl>()
        // CONDITION sub-blocks may be indented further (INDENT token precedes them)
        if (check(INDENT)) {
            advance()
            while (check(CONDITION)) conditions.add(parseConditionDecl())
            if (check(DEDENT)) advance()
        } else {
            while (check(CONDITION)) conditions.add(parseConditionDecl())
        }
        return FieldDecl(name, type, conditions, p)
    }

internal fun Parser.parseConditionDecl(): ConditionDecl {
        val p = currentPos()
        expect(CONDITION, "Expected CONDITION")
        val name = expectIdent("Expected condition name")
        expect(WHERE, "Expected WHEN after condition name")
        val expr = parseExpression()
        return ConditionDecl(name, expr, p)
    }

    // CONDITION name WHEN expr  (top-level named boolean expression)
internal fun Parser.parseNamedConditionDecl(): NamedConditionDecl {
        val p = currentPos()
        expect(CONDITION, "Expected CONDITION")
        val name = expectIdent("Expected condition name")
        expect(WHERE, "Expected WHEN after condition name")
        val expr = parseExpression()
        return NamedConditionDecl(name, expr, p)
    }

    // -------------------------------------------------------------------------
    // Type specifications
    // -------------------------------------------------------------------------

/**
 * Parse a hyphenated algorithm name like `AES-256-GCM`. The lexer splits it into
 * `AES` `-` `256` `-` `GCM` (a hyphen before a digit does not continue an identifier), so we
 * re-join identifier/number segments separated by `-` into one canonical string.
 */
internal fun Parser.parseAlgorithmName(): String {
        val sb = StringBuilder(expectAnyIdentifier("Expected algorithm name"))
        while (check(MINUS)) {
            advance()
            sb.append('-')
            sb.append(if (check(INTEGER_LIT)) advance().value else expectAnyIdentifier("Expected algorithm segment after '-'"))
        }
        return sb.toString()
    }

internal fun Parser.parseTypeSpec(): TypeSpec {
        val p = currentPos()
        return when {
            match(INTEGER)  -> TypeSpec.IntegerType(p)
            match(SMALLINT) -> TypeSpec.SmallIntType(p)
            match(BOOLEAN)  -> TypeSpec.BooleanType(p)
            match(DATE)     -> TypeSpec.DateType(p)
            match(TIME)     -> TypeSpec.TimeType(p)
            match(DATETIME) -> TypeSpec.DateTimeType(p)

            match(DECIMAL)  -> {
                val (prec, scale) = parsePrecisionScale(p)
                TypeSpec.DecimalType(prec, scale, p)
            }
            match(MONEY)    -> {
                val (prec, scale) = parsePrecisionScale(p)
                TypeSpec.MoneyType(prec, scale, p)
            }
            match(TEXT)     -> {
                val maxLen = if (check(LPAREN)) { advance(); val n = expectInt(); expect(RPAREN,"Expected ')'"); n } else null
                val sensitive = if (check(SENSITIVE)) { advance(); true } else false
                // §19.3 ENCRYPTED USING <alg> KEY <var> — field-level encryption metadata.
                var alg: String? = null
                var key: String? = null
                var mechanism: String? = null
                var policy: String? = null
                var purpose: Expression? = null
                if (sensitive && matchKeywordValue("ENCRYPTED")) {
                    if (!match(USING)) throw error("Expected USING after ENCRYPTED")
                    if (matchKeywordValue("MECHANISM")) {
                        mechanism = expectIdent("Expected mechanism after MECHANISM")
                            .uppercase()
                        if (mechanism !in setOf("CLASSICAL", "HYBRID-PQC", "PQC-ONLY")) {
                            throw error("Unknown crypto mechanism '$mechanism'")
                        }
                        if (matchKeywordValue("POLICY")) {
                            policy = expectIdent("Expected policy after POLICY").uppercase()
                            if (policy !in setOf(
                                    "REQUIRE-CLASSICAL",
                                    "REQUIRE-HYBRID",
                                    "ALLOW-CLASSICAL-FALLBACK",
                                    "REQUIRE-PQC",
                                )) {
                                throw error("Unknown crypto policy '$policy'")
                            }
                        }
                        policy = policy ?: when (mechanism) {
                            "CLASSICAL" -> "REQUIRE-CLASSICAL"
                            "HYBRID-PQC" -> "REQUIRE-HYBRID"
                            else -> "REQUIRE-PQC"
                        }
                        if (!match(KEY)) throw error("Expected KEY after crypto mechanism/policy")
                        key = if (check(STRING_LIT)) {
                            advance().value
                        } else {
                            throw error("Encrypted field KEY must be a string literal")
                        }
                        expectKeyword("PURPOSE", "Expected PURPOSE in encrypted field declaration")
                        if (!check(STRING_LIT)) {
                            throw error("Encrypted field PURPOSE must be a string literal")
                        }
                        purpose = parseLiteral()
                    } else {
                        alg = parseAlgorithmName()
                        if (!match(KEY)) throw error("Expected KEY after `ENCRYPTED USING <alg>`")
                        key = expectIdent("Expected key variable name after KEY")
                    }
                }
                TypeSpec.TextType(
                    maxLen,
                    sensitive,
                    p,
                    encryptedAlg = alg,
                    encryptKey = key,
                    encryptedMechanism = mechanism,
                    encryptionPolicy = policy,
                    encryptionPurpose = purpose,
                )
            }
            matchKeywordValue("BYTES") -> TypeSpec.BytesType(p)
            match(LIST)     -> { expect(OF, "Expected OF after LIST"); TypeSpec.ListOf(parseTypeSpec(), p) }
            match(FUTURE)   -> { expect(OF, "Expected OF after FUTURE"); TypeSpec.FutureOf(parseTypeSpec(), p) }
            match(MAP)      -> {
                expect(OF, "Expected OF after MAP")
                val keyT = parseTypeSpec()
                expect(TO, "Expected TO in MAP OF K TO V")
                TypeSpec.MapOf(keyT, parseTypeSpec(), p)
            }
            match(UUID)     -> TypeSpec.UuidType(p)
            check(IDENTIFIER) || isSoftKeyword(peek().type) -> TypeSpec.NamedType(advance().value, p)
            else -> throw error("Expected type specification, got '${peek().value}'")
        }
    }

internal fun Parser.parsePrecisionScale(p: SourcePosition): Pair<Int, Int> {
        if (!check(LPAREN)) return Pair(10, 2)
        expect(LPAREN, "Expected '('")
        // Handle compact form MONEY(12.2) where lexer emits a single DECIMAL_LIT "12.2"
        if (check(DECIMAL_LIT)) {
            val v = advance().value
            val dot = v.indexOf('.')
            val prec = if (dot >= 0) v.substring(0, dot).toIntOrNull() ?: 10 else v.toIntOrNull() ?: 10
            val scale = if (dot >= 0) v.substring(dot + 1).toIntOrNull() ?: 0 else 0
            expect(RPAREN, "Expected ')'")
            return Pair(prec, scale)
        }
        val prec = expectInt()
        val sep  = if (check(COMMA)) { advance(); true } else if (check(DOT)) { advance(); true } else false
        val scale = if (sep) expectInt() else 0
        expect(RPAREN, "Expected ')'")
        return Pair(prec, scale)
    }

    // -------------------------------------------------------------------------
    // Type aliases  —  DEFINE TYPE Name IS typespec
    // -------------------------------------------------------------------------

internal fun Parser.parseTypeAlias(): TypeAliasDecl {
        val p = currentPos()
        expect(DEFINE, "Expected DEFINE")
        // consume the bare "TYPE" identifier
        if (!check(IDENTIFIER) || peek().value.uppercase() != "TYPE") throw error("Expected TYPE after DEFINE")
        advance()
        val name = expectIdent("Expected type alias name")
        // `IS` is a reserved keyword token, never an IDENTIFIER — match the keyword directly.
        expect(IS, "Expected IS after type alias name")
        val target = parseTypeSpec()
        return TypeAliasDecl(name, target, p)
    }

// DEFINE FLOW "name":
//   INITIAL STATE "name"
//   STATE "name"
//   FINAL STATE "name"
//   ON "event" FROM "source" TO "target"
// END-FLOW
internal fun Parser.parseFlowDecl(): FlowDecl {
    val p = currentPos()
    expect(DEFINE, "Expected DEFINE")
    expectKeyword("FLOW", "Expected FLOW after DEFINE")
    val name = boundedFlowName(expectString("Expected flow name"), "Flow name")
    expect(COLON, "Expected ':' after flow name")

    val states = mutableListOf<FlowStateDecl>()
    val transitions = mutableListOf<FlowTransitionDecl>()
    var initialState: String? = null
    var indented = false

    if (match(INDENT)) indented = true
    while (!check(EOF) && peek().value != "END-FLOW") {
        if (indented && check(DEDENT) && peek(1).value == "END-FLOW") break
        while (check(INDENT) || check(DEDENT)) advance()
        if (isAtEnd() || peek().value == "END-FLOW") break

        val itemPos = currentPos()
        when {
            matchKeywordValue("INITIAL") -> {
                expectKeyword("STATE", "Expected STATE after INITIAL")
                initialState = boundedFlowName(
                    expectString("Expected initial state name"),
                    "Initial state name",
                )
                states.add(FlowStateDecl(initialState, true, false, itemPos))
            }
            matchKeywordValue("FINAL") -> {
                expectKeyword("STATE", "Expected STATE after FINAL")
                states.add(
                    FlowStateDecl(
                        boundedFlowName(
                            expectString("Expected final state name"),
                            "Final state name",
                        ),
                        false,
                        true,
                        itemPos,
                    ),
                )
            }
            matchKeywordValue("STATE") -> {
                states.add(
                    FlowStateDecl(
                        boundedFlowName(expectString("Expected state name"), "State name"),
                        false,
                        false,
                        itemPos,
                    ),
                )
            }
            match(ON) -> {
                transitions.add(
                    FlowTransitionDecl(
                        boundedFlowName(
                            expectString("Expected transition event"),
                            "Event name",
                        ),
                        expect(FROM, "Expected FROM after transition event").let {
                            boundedFlowName(
                                expectString("Expected transition source state"),
                                "Source state name",
                            )
                        },
                        expect(TO, "Expected TO after transition source state").let {
                            boundedFlowName(
                                expectString("Expected transition target state"),
                                "Target state name",
                            )
                        },
                        itemPos,
                    ),
                )
            }
            else -> throw error(
                "Expected INITIAL STATE, STATE, FINAL STATE, or ON in flow declaration",
            )
        }
        if (states.size > MAX_FLOW_STATES) {
            throw error("Flow '$name' exceeds $MAX_FLOW_STATES states")
        }
        if (transitions.size > MAX_FLOW_TRANSITIONS) {
            throw error("Flow '$name' exceeds $MAX_FLOW_TRANSITIONS transitions")
        }
    }

    if (indented && check(DEDENT)) advance()
    expectKeyword("END-FLOW", "Expected END-FLOW after flow declaration")
    return FlowDecl(name, initialState, states, transitions, p)
}

internal fun Parser.parseDurableWorkflowDecl(): DurableWorkflowDecl {
    val p = currentPos()
    expect(DEFINE, "Expected DEFINE")
    expectKeyword("DURABLE", "Expected DURABLE after DEFINE")
    expectKeyword("WORKFLOW", "Expected WORKFLOW after DURABLE")
    val name = boundedFlowName(expectString("Expected durable workflow name"), "Workflow name")
    expect(VERSION, "Expected VERSION after durable workflow name")
    val version = boundedFlowName(
        expectString("Expected durable workflow version string"),
        "Workflow version",
    )
    expect(COLON, "Expected ':' after durable workflow version")

    val inputs = mutableListOf<FieldDecl>()
    val steps = mutableListOf<DurableWorkflowStep>()
    var initialStep: String? = null
    while (!check(EOF) && peek().value != "END-WORKFLOW") {
        while (check(INDENT) || check(DEDENT)) advance()
        if (check(EOF) || peek().value == "END-WORKFLOW") break
        val itemPos = currentPos()
        when {
            match(INPUT) -> {
                expect(COLON, "Expected ':' after INPUT")
                if (!match(INDENT)) throw error("Expected indented durable workflow inputs")
                while (!check(DEDENT) && !check(EOF)) {
                    inputs.add(parseFieldDecl())
                    while (check(INDENT) || check(DEDENT)) {
                        if (check(DEDENT) && peek(1).value == "INITIAL") break
                        if (check(DEDENT) && peek(1).value == "STEP") break
                        advance()
                    }
                    if (check(DEDENT)) break
                }
                if (check(DEDENT)) advance()
            }
            matchKeywordValue("INITIAL") -> {
                expectKeyword("STEP", "Expected STEP after INITIAL")
                if (initialStep != null) {
                    throw error("Durable workflow '$name' has more than one initial step")
                }
                initialStep = boundedFlowName(
                    expectString("Expected initial step name"),
                    "Initial step name",
                )
            }
            matchKeywordValue("STEP") -> {
                val stepName = boundedFlowName(
                    expectString("Expected workflow step name"),
                    "Workflow step name",
                )
                expect(COLON, "Expected ':' after workflow step name")
                steps.add(DurableWorkflowStep(stepName, parseBlock(), itemPos))
            }
            else -> throw error(
                "Expected INPUT, INITIAL STEP, or STEP in durable workflow declaration",
            )
        }
    }

    expectKeyword("END-WORKFLOW", "Expected END-WORKFLOW after durable workflow declaration")
    return DurableWorkflowDecl(name, version, inputs, initialStep, steps, p)
}

private fun Parser.boundedFlowName(value: String, label: String): String {
    val bytes = value.toByteArray(Charsets.UTF_8).size
    if (bytes > MAX_FLOW_NAME_BYTES) {
        throw error("$label exceeds $MAX_FLOW_NAME_BYTES UTF-8 bytes")
    }
    return value
}

private const val MAX_FLOW_NAME_BYTES = 256
private const val MAX_FLOW_STATES = 4_096
private const val MAX_FLOW_TRANSITIONS = 65_536

    // -------------------------------------------------------------------------
    // Constants
    // -------------------------------------------------------------------------

internal fun Parser.parseConstant(): ConstantDecl {
        val p = currentPos()
        expect(DEFINE, "Expected DEFINE")
        val name = expectIdent("Expected constant name")
        expect(COLON, "Expected ':' after constant name")
        val type = parseTypeSpec()
        expect(EQ, "Expected '=' after type")
        val value = parseLiteral() ?: throw error("Expected literal value for constant")
        return ConstantDecl(name, type, value, p)
    }

    // -------------------------------------------------------------------------
    // Data section
    // -------------------------------------------------------------------------

internal fun Parser.parseDataSection(): DataSection {
        val p = currentPos()
        expect(DATA, "Expected DATA")
        expect(COLON, "Expected ':' after DATA")
        skipWs()
        val items = mutableListOf<DataItem>()
        if (match(INDENT)) {
            while (!check(DEDENT) && !check(EOF)) {
                skipWs()
                if (check(DEDENT) || check(EOF)) break
                items.add(parseDataItem())
                skipWs()
            }
            if (check(DEDENT)) advance()
        }
        return DataSection(items, p)
    }

internal fun Parser.parseDataItem(): DataItem {
        val p    = currentPos()
        val name = expectIdent("Expected variable name")
        // Support type-inferred form: `name = expr`
        if (check(EQ)) {
            advance()
            val init = parseExpression()
            return DataItem(name, null, init, p)
        }
        expect(COLON, "Expected ':' after variable name")
        val type = parseTypeSpec()
        val init = if (match(EQ)) parseExpression() else null
        return DataItem(name, type, init, p)
    }

    // -------------------------------------------------------------------------
    // File section
    // -------------------------------------------------------------------------

internal fun Parser.parseFileSection(): FileSection {
        val p = currentPos()
        expect(FILES, "Expected FILES")
        expect(COLON, "Expected ':' after FILES")
        skipWs()
        val files = mutableListOf<FileDecl>()
        if (match(INDENT)) {
            while (!check(DEDENT) && !check(EOF)) {
                skipWs(); if (check(DEDENT) || check(EOF)) break
                files.add(parseFileDecl()); skipWs()
            }
            if (check(DEDENT)) advance()
        }
        return FileSection(files, p)
    }

internal fun Parser.parseFileDecl(): FileDecl {
        val p       = currentPos()
        val rawName = peek().rawValue
        val name    = expectIdent("Expected file name")
        expect(AS, "Expected AS")
        val org    = when {
            matchKeywordValue("SEQUENTIAL") -> FileOrg.SEQUENTIAL
            matchKeywordValue("INDEXED")    -> FileOrg.INDEXED
            else                            -> FileOrg.SEQUENTIAL
        }
        val format = when {
            peek().value == "CSV"   -> { advance(); FileFormat.CSV   }
            peek().value == "FIXED" -> { advance(); FileFormat.FIXED }
            peek().value == "BINARY"-> { advance(); FileFormat.BINARY }
            peek().value == "TEXT"  -> { advance(); FileFormat.TEXT  }
            else                    -> FileFormat.TEXT
        }
        expect(RECORD, "Expected RECORD")
        val recType = expectIdent("Expected record type")
        val mode    = when { match(FOR) -> when { match(INPUT) -> FileMode.INPUT; match(OUTPUT) -> FileMode.OUTPUT; match(EXTEND) -> FileMode.EXTEND; else -> null }; else -> null }
        val key     = if (match(KEY)) expectIdent("Expected key field") else null
        return FileDecl(name, org, format, recType, mode, key, p, rawName)
    }

    // -------------------------------------------------------------------------
    // Procedure
    // -------------------------------------------------------------------------

internal fun Parser.parseVariantDecl(): VariantDecl {
        val p = currentPos()
        expect(VARIANT, "Expected VARIANT")
        val name = expectIdent("Expected variant type name")
        if (peek().value != "IS") throw error("Expected IS after variant name")
        advance() // IS
        skipWs()
        val cases = mutableListOf<VariantCase>()
        // Skip optional leading pipe
        if (check(LBRACKET)) advance()  // not expected but handle gracefully
        // Parse: [|] CaseName [WITH field: Type, ...] [| CaseName ...]
        fun parseCase(): VariantCase {
            val cp = currentPos()
            val caseName = expectIdent("Expected variant case name")
            val fields = mutableListOf<FieldDecl>()
            if (match(WITH)) {
                fields.add(parseFieldDecl())
                while (check(COMMA)) { advance(); fields.add(parseFieldDecl()) }
            }
            return VariantCase(caseName, fields, cp)
        }
        // Skip INDENT if present
        if (check(INDENT)) advance()
        while (!check(DEDENT) && !check(END_VARIANT) && !isAtEnd()) {
            skipWs()
            if (check(DEDENT) || check(END_VARIANT) || isAtEnd()) break
            if (check(PIPE)) advance()  // | separator between cases
            skipWs()
            // Check for IDENTIFIER (start of a case name)
            if (!check(IDENTIFIER)) break
            cases.add(parseCase())
            skipWs()
        }
        if (check(DEDENT)) advance()
        if (check(END_VARIANT)) advance()
        return VariantDecl(name, cases, p)
    }

    // MATCH expr: WHEN pattern: body ... [OTHERWISE: body] END-MATCH
