package org.kobol_lang.parser

import org.kobol_lang.lexer.TokenType.*
import org.kobol_lang.parser.ast.*

internal fun Parser.parseAuthenticateTokenStatement(): AuthenticateTokenStatement {
    val pos = currentPos()
    expectKeyword("AUTHENTICATE", "Expected AUTHENTICATE")
    expectKeyword("TOKEN", "Expected TOKEN after AUTHENTICATE")
    val token = parseExpression()
    expect(USING, "Expected USING after token")
    val validator = parseExpression()
    expect(GIVING, "Expected GIVING after validator")
    return AuthenticateTokenStatement(token, validator, parseReference(), pos)
}

internal fun Parser.parseGenerateOpenApiStatement(): GenerateOpenApiStatement {
    val pos = currentPos()
    expectKeyword("GENERATE", "Expected GENERATE")
    expectKeyword("OPENAPI", "Expected OPENAPI after GENERATE")
    expect(FROM, "Expected FROM after OPENAPI")
    val metadata = parseExpression()
    expectKeyword("WITH", "Expected WITH after metadata")
    val catalog = parseExpression()
    expect(USING, "Expected USING after endpoint catalog")
    val generator = parseExpression()
    expect(GIVING, "Expected GIVING after generator")
    return GenerateOpenApiStatement(metadata, catalog, generator, parseReference(), pos)
}

internal fun Parser.parseRequireScopeStatement(): RequireScopeStatement {
    val pos = currentPos()
    expectKeyword("REQUIRE", "Expected REQUIRE")
    expectKeyword("SCOPE", "Expected SCOPE after REQUIRE")
    val scope = parseExpression()
    expect(USING, "Expected USING after required scope")
    return RequireScopeStatement(scope, parseExpression(), pos)
}

internal fun Parser.parseCheckCorsStatement(): CheckCorsStatement {
    val pos = currentPos()
    expectKeyword("CHECK", "Expected CHECK")
    expectKeyword("CORS", "Expected CORS after CHECK")
    val request = parseExpression()
    expect(USING, "Expected USING after CORS request")
    val policy = parseExpression()
    expect(GIVING, "Expected GIVING after CORS policy")
    return CheckCorsStatement(request, policy, parseReference(), pos)
}
