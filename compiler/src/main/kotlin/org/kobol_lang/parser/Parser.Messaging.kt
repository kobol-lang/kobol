package org.kobol_lang.parser

import org.kobol_lang.parser.ast.PublishMessageStatement
import org.kobol_lang.parser.ast.ConsumeMessageStatement
import org.kobol_lang.parser.ast.RetryMessageStatement
import org.kobol_lang.parser.ast.RejectMessageStatement
import org.kobol_lang.lexer.TokenType.*

internal fun Parser.parsePublishMessageStatement(): PublishMessageStatement {
    val pos = currentPos()
    expectKeyword("PUBLISH", "Expected PUBLISH")
    val message = parseExpression()
    expect(USING, "Expected USING after message")
    return PublishMessageStatement(message, parseExpression(), pos)
}

internal fun Parser.parseConsumeMessageStatement(): ConsumeMessageStatement {
    val pos = currentPos()
    expectKeyword("CONSUME", "Expected CONSUME")
    expect(USING, "Expected USING after CONSUME")
    val consumer = parseExpression()
    expect(AS, "Expected AS after consumer")
    val messageName = expectIdent("Expected message name after AS")
    expect(COLON, "Expected ':' after message name")
    val body = parseBlock()
    expectKeyword("END-CONSUME", "Expected END-CONSUME after consumer block")
    return ConsumeMessageStatement(consumer, messageName, body, pos)
}

internal fun Parser.parseRetryMessageStatement(): RetryMessageStatement {
    val pos = currentPos()
    expectKeyword("RETRY", "Expected RETRY")
    expectKeyword("MESSAGE", "Expected MESSAGE after RETRY")
    return RetryMessageStatement(pos)
}

internal fun Parser.parseRejectMessageStatement(): RejectMessageStatement {
    val pos = currentPos()
    expectKeyword("REJECT", "Expected REJECT")
    expectKeyword("MESSAGE", "Expected MESSAGE after REJECT")
    return RejectMessageStatement(pos)
}
