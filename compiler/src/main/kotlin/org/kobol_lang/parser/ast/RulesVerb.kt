package org.kobol_lang.parser.ast

import org.kobol_lang.lexer.SourcePosition

data class EvaluatePolicyStatement(
    val policyName: String,
    val policyVersion: String,
    val facts: Expression,
    val runtime: Expression,
    val giving: Reference,
    override val pos: SourcePosition,
) : Statement()
