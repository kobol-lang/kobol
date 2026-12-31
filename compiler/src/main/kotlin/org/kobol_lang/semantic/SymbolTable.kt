package org.kobol_lang.semantic

import org.kobol_lang.lexer.SourcePosition
import org.kobol_lang.parser.ast.Expression
import org.kobol_lang.parser.ast.FlowDecl

// =============================================================================
//  Kobol runtime type system
// =============================================================================

sealed class KobolType {
    object IntegerType   : KobolType() { override fun toString() = "INTEGER" }
    object SmallIntType  : KobolType() { override fun toString() = "SMALLINT" }
    object BooleanType   : KobolType() { override fun toString() = "BOOLEAN" }
    object DateType      : KobolType() { override fun toString() = "DATE" }
    object TimeType      : KobolType() { override fun toString() = "TIME" }
    object DateTimeType  : KobolType() { override fun toString() = "DATETIME" }
    object UnknownType   : KobolType() { override fun toString() = "UNKNOWN" }
    object VoidType      : KobolType() { override fun toString() = "VOID" }
    object UuidType      : KobolType() { override fun toString() = "UUID" }

    data class DecimalType(val precision: Int, val scale: Int) : KobolType() {
        override fun toString() = "DECIMAL($precision,$scale)"
    }
    data class MoneyType(val precision: Int, val scale: Int) : KobolType() {
        override fun toString() = "MONEY($precision,$scale)"
    }
    data class TextType(val maxLength: Int?) : KobolType() {
        override fun toString() = if (maxLength != null) "TEXT($maxLength)" else "TEXT"
    }
    object BytesType : KobolType() { override fun toString() = "BYTES" }
    data class ListType(val elementType: KobolType) : KobolType() {
        override fun toString() = "LIST OF $elementType"
    }
    data class MapType(val keyType: KobolType, val valueType: KobolType) : KobolType() {
        override fun toString() = "MAP OF $keyType TO $valueType"
    }
    data class FutureType(val elementType: KobolType) : KobolType() {
        override fun toString() = "FUTURE OF $elementType"
    }
    data class RecordRefType(val name: String) : KobolType() {
        override fun toString() = name
    }
    data class VariantRefType(val name: String) : KobolType() {
        override fun toString() = name
    }

    /**
     * A reference to a JVM/Java object. [ownerName] is the SOURCE-written owner of the `NEW`
     * that produced it (an IMPORT alias or a dotted FQN, e.g. "SB" or "java.util.ArrayList") when
     * the concrete class is statically known, or null when the class is erased (exception
     * bindings, JDBC rows, cross-procedure JAVA-OBJECT params/returns). Resolution of [ownerName]
     * to a JVM internal name is deferred to codegen (`resolveConstructorOwner`) so the alias
     * source of truth never forks (F21). A null owner is the opaque "some Object" default and
     * behaves exactly as before — codegen treats it as `java/lang/Object`.
     */
    data class JavaObjectType(val ownerName: String? = null) : KobolType() {
        override fun toString() = if (ownerName != null) "JAVA-OBJECT($ownerName)" else "JAVA-OBJECT"
    }

    /** True if this type participates in numeric arithmetic. */
    fun isNumeric() = this is IntegerType || this is SmallIntType ||
                      this is DecimalType || this is MoneyType

    /** True if both sides of an assignment are compatible (no explicit conversion needed). */
    fun isAssignableTo(target: KobolType): Boolean = when {
        this == target                          -> true
        this is UnknownType || target is UnknownType -> true
        // Any two JAVA-OBJECTs are assignment-compatible regardless of carried class: a known
        // class flows into an opaque slot and vice versa (data-class equality on ownerName must
        // not make `JavaObjectType("SB")` incompatible with a plain `JavaObjectType`).
        this is JavaObjectType && target is JavaObjectType -> true
        this is IntegerType && target is SmallIntType -> true
        this is SmallIntType && target is IntegerType -> true
        this.isNumeric() && target.isNumeric()  -> true
        this is TextType && target is TextType  -> true
        else                                    -> false
    }
}

// =============================================================================
//  Symbol hierarchy
// =============================================================================

sealed class Symbol {
    abstract val name: String
    abstract val pos: SourcePosition

    data class Variable(
        override val name: String,
        val type: KobolType,
        val mutable: Boolean = true,
        override val pos: SourcePosition,
    ) : Symbol()

    data class Constant(
        override val name: String,
        val type: KobolType,
        val value: Any,
        override val pos: SourcePosition,
    ) : Symbol()

    data class FlowSymbol(
        override val name: String,
        val declaration: FlowDecl,
        override val pos: SourcePosition,
    ) : Symbol()

    data class ProcedureSymbol(
        override val name: String,
        val params: List<Param>,
        val returnType: KobolType?,
        override val pos: SourcePosition,
        val isAsync: Boolean = false,
        val deprecated: String? = null,
    ) : Symbol() {
        data class Param(val name: String, val type: KobolType)
    }

    data class RecordSymbol(
        override val name: String,
        val fields: LinkedHashMap<String, KobolType>,
        val conditions: Map<String, String>,  // conditionName → fieldName
        override val pos: SourcePosition,
    ) : Symbol()

    data class VariantSymbol(
        override val name: String,
        val cases: List<CaseInfo>,
        override val pos: SourcePosition,
    ) : Symbol() {
        data class CaseInfo(val name: String, val fields: LinkedHashMap<String, KobolType>)
    }

    /** Top-level named boolean expression registered by CONDITION declarations. */
    data class NamedCondition(
        override val name: String,
        val expr: Expression,
        override val pos: SourcePosition,
    ) : Symbol()
}

// =============================================================================
//  Symbol table with lexical scoping
// =============================================================================

class SymbolTable {
    private val scopes = ArrayDeque<Scope>()

    // -----------------------------------------------------------------
    // Lookup caches — invalidated on every scope change or define().
    //
    // resolve() cache: maps name → Symbol? (null = "looked up, not found")
    //   getOrPut stores null correctly, so absent-key vs null-value are
    //   distinguished by HashMap's containsKey semantics via getOrPut.
    //
    // allVisibleNames cache: rebuilt lazily; set to null on invalidation.
    // -----------------------------------------------------------------
    private val resolveCache       = HashMap<String, Symbol?>()
    private var visibleNamesCache: Set<String>? = null

    private fun invalidateCaches() {
        resolveCache.clear()
        visibleNamesCache = null
    }

    data class Scope(val name: String, val symbols: LinkedHashMap<String, Symbol> = LinkedHashMap())

    init { enterScope("GLOBAL") }

    fun enterScope(name: String) { scopes.addLast(Scope(name)); invalidateCaches() }

    fun exitScope() {
        check(scopes.size > 1) { "Cannot exit global scope" }
        scopes.removeLast()
        invalidateCaches()
    }

    fun define(symbol: Symbol) {
        scopes.last().symbols[symbol.name] = symbol
        // Invalidate only this key in the resolve cache (the name may now shadow
        // an outer definition), and drop the visible-names snapshot.
        resolveCache.remove(symbol.name)
        visibleNamesCache = null
    }

    /** Returns the existing symbol with this name in the current scope, or null if not yet defined. */
    fun resolveInCurrentScope(name: String): Symbol? = scopes.last().symbols[name]

    /**
     * Resolve name searching from innermost scope outward.
     * Result is cached for O(1) repeated lookups within the same scope frame.
     */
    fun resolve(name: String): Symbol? {
        // getOrPut stores null correctly: subsequent calls with the same key
        // return the cached null without re-walking the scope chain.
        if (resolveCache.containsKey(name)) return resolveCache[name]
        var found: Symbol? = null
        for (scope in scopes.reversed()) {
            val sym = scope.symbols[name]
            if (sym != null) { found = sym; break }
        }
        resolveCache[name] = found
        return found
    }

    /**
     * All names visible in the current scope chain (for "did you mean?" lookup).
     * Built once per scope frame and reused until the frame changes.
     */
    fun allVisibleNames(): Set<String> =
        visibleNamesCache ?: buildVisibleNames().also { visibleNamesCache = it }

    private fun buildVisibleNames(): Set<String> {
        val capacity = scopes.sumOf { it.symbols.size }
        val names = LinkedHashSet<String>(capacity * 2)   // pre-size to avoid rehashing
        for (scope in scopes.reversed()) names.addAll(scope.symbols.keys)
        return names
    }

    /** Names in just the current (innermost) scope. */
    fun currentScopeNames(): Collection<String> = scopes.last().symbols.keys

    fun currentScopeName(): String = scopes.last().name

    fun scopeNameOf(name: String): String? {
        for (scope in scopes.reversed()) {
            if (scope.symbols.containsKey(name)) return scope.name
        }
        return null
    }
}
