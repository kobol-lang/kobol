package org.kobol_lang.parser

import org.kobol_lang.lexer.SourcePosition

class ParseException(
    message: String,
    val pos: SourcePosition,
    val sourceLine: String = "",
) : Exception("${pos}: $message")
