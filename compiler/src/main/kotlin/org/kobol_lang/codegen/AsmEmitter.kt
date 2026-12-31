package org.kobol_lang.codegen

import org.kobol_lang.parser.ast.*
import org.kobol_lang.semantic.KobolType
import org.kobol_lang.semantic.Symbol
import org.kobol_lang.semantic.TypeChecker
import org.objectweb.asm.*
import org.objectweb.asm.Opcodes.*
import java.io.File

/**
 * Kobol AST → JVM bytecode using ObjectWeb ASM 9.7.
 *
 * Emits .class files directly — no javac dependency at runtime.
 *
 * Strategy (mirrors JavaTranspiler structure):
 *   - One outer class per PROGRAM  (public final)
 *   - One static inner class per RECORD
 *   - DATA items → private static fields on outer class
 *   - PROCEDURE → private static method on outer class
 *   - public static void main(String[]) → calls MAIN procedure
 *
 * JVM type mapping:
 *   INTEGER    → long      (J)
 *   SMALLINT   → int       (I)
 *   BOOLEAN    → boolean   (Z)
 *   TEXT       → String    (Ljava/lang/String;)
 *   DECIMAL/MONEY → BigDecimal  (Ljava/math/BigDecimal;)
 *   DATE       → LocalDate (Ljava/time/LocalDate;)
 *   TIME       → LocalTime (Ljava/time/LocalTime;)
 *   DATETIME   → LocalDateTime
 *   LIST OF T  → ArrayList (Ljava/util/ArrayList;)
 *   Record     → inner class
 */
class AsmEmitter(
    internal val checker: TypeChecker,
    internal val moduleRegistry: org.kobol_lang.semantic.ModuleRegistry = org.kobol_lang.semantic.ModuleRegistry(),
) {

    // Synthetic concurrent-branch methods accumulated during procedure emission.
    // Maps synthetic method name → (branch statements, owner class name).
    internal val pendingSyntheticMethods = mutableListOf<Triple<String, String, List<Statement>>>()
    internal data class TransactionCallback(
        val methodName: String,
        val owner: String,
        val statement: TransactionStatement,
        val captures: List<LocalVar>,
    )
    internal val pendingTransactionMethods = mutableListOf<TransactionCallback>()
    internal data class ConsumerCallback(
        val methodName: String,
        val owner: String,
        val statement: ConsumeMessageStatement,
        val captures: List<LocalVar>,
    )
    internal val pendingConsumerMethods = mutableListOf<ConsumerCallback>()
    internal val pendingResilienceMethods =
        mutableListOf<Triple<String, String, ResilienceBlockStatement>>()
    // Synthetic PARALLEL FOR EACH body methods: (methodName, owner, (variable, stmt))
    internal val pendingSyntheticParallelMethods = mutableListOf<Triple<String, String, Pair<String, ParallelForEachStatement>>>()
    internal var concBlockCounter = 0
    /** Set to true when any LOG statement is encountered during emission. */
    internal var emitsLog = false
    internal val namedConditions = mutableMapOf<String, Expression>()
    /**
     * Variant case construction index: UPPERCASE case name → (variant type name, the case decl).
     * Lets [emitBuiltin] recognise `Shipped("X")` / `Shipped(tracking: "X")` as a variant
     * construction (NEW + ctor) rather than an unknown stdlib call. Populated in [emit].
     */
    internal var variantCaseIndex: Map<String, Pair<String, VariantCase>> = emptyMap()
    /**
     * Import alias → JVM binary class name (slash-separated, original case).
     * Built from `program.imports` each time [emit] is called.
     * Keys are UPPERCASE to match Kobol's identifier normalisation.
     * Example: "LOCALDATE" → "java/time/LocalDate"
     */
    internal var importAliasMap: Map<String, String> = emptyMap()
    /** Names of DATA section items (static fields on the outer class). */
    internal var dataSectionNames: Set<String> = emptySet()
    internal var flowFields: Map<String, String> = emptyMap()
    internal var jobFields: Map<String, String> = emptyMap()
    internal var workflowFields: Map<String, String> = emptyMap()
    internal var workflowInputNames: Set<String> = emptySet()
    internal var jobProcedures: List<ProcedureDecl> = emptyList()
    /** DEFINE constants: name → literal expression, populated in [emit]. */
    internal val constantExprs: MutableMap<String, Expression> = mutableMapOf()
    /** FILES section declarations keyed by UPPERCASE file name, populated in [emit]. */
    internal var fileDecls: Map<String, FileDecl> = emptyMap()
    /**
     * Set to a record name while emitting that record's CONDITION predicate methods.
     * Lets [inferExprType] type `__self.field` references (which the type checker never
     * saw, since they are synthesised during codegen). Null during all other emission.
     */
    internal var conditionSelfRecord: String? = null
    /** Endpoint handler methods deferred until emitProgramClass (Triple: owner, proc, handler). */
    internal data class EndpointCallback(
        val owner: String,
        val procedure: ProcedureDecl,
        val endpoint: EndpointHandler,
        val captures: List<LocalVar>,
    )
    internal val pendingEndpoints = mutableListOf<EndpointCallback>()
    internal val pendingEndpointMethods = mutableMapOf<String, MutableList<Any>>() // placeholder — unused, see pendingEndpoints

    /**
     * Classpath-aware interop symbol resolver (challenge enabler **E2**). Lazily reads
     * imported classes' real signatures so an interop `CALL` links to the true JVM
     * descriptor instead of a Kobol-side guess. Lazy so programs that never make an
     * interop call pay nothing (P5); built from [org.kobol_lang.KobolHome.compileClasspath] =
     * the runtime libs plus the project's resolved user dependencies (F27), so a CALL/NEW
     * against a Maven/Gradle dep reads that dep's real signatures.
     */
    internal val classpathResolver: org.kobol_lang.semantic.ClasspathSymbolResolver by lazy {
        org.kobol_lang.semantic.ClasspathSymbolResolver(org.kobol_lang.KobolHome.compileClasspath())
    }

    /**
     * Compile the program to bytecode.
     * Returns a map from class binary name (slash-separated) → bytecode bytes.
     * The outer class appears first; inner classes follow.
     */
    fun emit(program: Program, className: String? = null): Map<String, ByteArray> {
        val result = LinkedHashMap<String, ByteArray>()
        val outerName = className ?: javaClass(program.name)
        // Reset per-program state
        pendingSyntheticMethods.clear()
        pendingTransactionMethods.clear()
        pendingConsumerMethods.clear()
        pendingResilienceMethods.clear()
        pendingSyntheticParallelMethods.clear()
        concBlockCounter = 0
        emitsLog = false
        namedConditions.clear()
        pendingEndpoints.clear()
        pendingEndpointMethods.clear()
        for (cond in program.namedConditions) namedConditions[cond.name] = cond.expr
        variantCaseIndex = buildMap {
            for (v in program.variants) for (c in v.cases) put(c.name.uppercase(), v.name to c)
        }
        dataSectionNames = program.dataSection?.items?.map { it.name }?.toSet() ?: emptySet()
        flowFields = program.flows.mapIndexed { index, flow ->
            flow.name.uppercase() to "__FLOW_$index"
        }.toMap()
        jobProcedures = program.procedures.filter { it.name in checker.jobProcedureNames }
        jobFields = jobProcedures.mapIndexed { index, procedure ->
            procedure.name to "__JOB_$index"
        }.toMap()
        workflowFields = program.durableWorkflows.mapIndexed { index, workflow ->
            workflow.name.uppercase() to "__WORKFLOW_$index"
        }.toMap()
        workflowInputNames = emptySet()
        constantExprs.clear()
        for (c in program.constants) constantExprs[c.name] = c.value
        fileDecls = program.fileSection?.files?.associateBy { it.name.uppercase() } ?: emptyMap()

        // Build import alias map: UPPERCASE_ALIAS → "java/time/LocalDate" (original-case JVM path)
        // imp.qualifiedName now has original case from Token.rawValue (e.g. "java.time.LocalDate")
        // imp.alias is UPPERCASE from the lexer (e.g. "LD" from "AS LD")
        importAliasMap = program.imports.associate { imp ->
            val alias = (imp.alias ?: imp.qualifiedName.substringAfterLast('.')).uppercase()
            alias to imp.qualifiedName.replace('.', '/')
        }

        // Pre-scan for LOG usage to decide whether to emit SLF4J field
        emitsLog = hasLogStatements(program)

        // Emit VARIANT sealed class hierarchies
        for (variantDecl in program.variants) {
            val variantResult = emitVariantClasses(variantDecl, outerName)
            result.putAll(variantResult)
        }

        // Emit inner RECORD classes
        for (rec in program.records) {
            val innerName = "$outerName\$${javaClass(rec.name)}"
            result[innerName] = emitRecordClass(rec, outerName)
        }

        // Emit the outer program class
        result[outerName] = emitProgramClass(program, outerName)

        // Emit any synthetic concurrent-branch methods as standalone lambdas
        // (they were already written into the program ClassWriter; nothing extra here)

        return result
    }

    /**
     * Write all class files to [outputDir].
     */
    fun emitToDir(program: Program, outputDir: File, className: String? = null): List<File> {
        val files = mutableListOf<File>()
        for ((name, bytes) in emit(program, className)) {
            val f = File(outputDir, "${name.replace('/', File.separatorChar)}.class")
            f.parentFile?.mkdirs()
            f.writeBytes(bytes)
            files.add(f)
        }
        return files
    }

    // -------------------------------------------------------------------------
    // RECORD inner class
    // -------------------------------------------------------------------------

    private fun emitRecordClass(rec: RecordDecl, outerName: String): ByteArray {
        // COMPUTE_FRAMES merges stack types at branch targets via getCommonSuperClass, which
        // reflectively loads both classes. Our generated record/variant classes ("$outerName$…")
        // are NOT on the compiler's classpath → the default impl throws ClassNotFoundException
        // (hit by the null-guard branch in emitRecordCopy's deep copy). They all extend Object
        // directly (no record extends another), so Object is the correct common super for any
        // pair involving one; defer to the default only for real (loadable) JDK/runtime types.
        val cw   = object : ClassWriter(ClassWriter.COMPUTE_FRAMES) {
            override fun getCommonSuperClass(type1: String, type2: String): String =
                if (type1.startsWith("$outerName\$") || type2.startsWith("$outerName\$"))
                    "java/lang/Object"
                else super.getCommonSuperClass(type1, type2)
        }
        val name = "$outerName\$${javaClass(rec.name)}"
        cw.visit(JVM_VERSION, ACC_PUBLIC or ACC_STATIC or ACC_FINAL,
            name, null, "java/lang/Object", null)

        // Fields
        for (f in rec.fields) {
            val jvmType = jvmDescriptor(checker.toKobolType(f.type))
            cw.visitField(ACC_PUBLIC, javaIdent(f.name), jvmType, null, null).visitEnd()
        }

        // Default constructor
        val init = cw.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null)
        init.visitCode()
        init.visitVarInsn(ALOAD, 0)
        init.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
        // Initialize BigDecimal fields to ZERO
        for (f in rec.fields) {
            val kt = checker.toKobolType(f.type)
            if (kt is KobolType.MoneyType || kt is KobolType.DecimalType) {
                init.visitVarInsn(ALOAD, 0)
                init.visitFieldInsn(GETSTATIC, BIGDECIMAL, "ZERO", "L$BIGDECIMAL;")
                init.visitFieldInsn(PUTFIELD, name, javaIdent(f.name), "L$BIGDECIMAL;")
            } else if (kt is KobolType.TextType) {
                init.visitVarInsn(ALOAD, 0)
                init.visitLdcInsn("")
                init.visitFieldInsn(PUTFIELD, name, javaIdent(f.name), "L$STRING;")
            } else if (kt is KobolType.UuidType) {
                // Spec §6: UUID defaults to the Nil UUID (else field is null → NPE on use).
                init.visitVarInsn(ALOAD, 0)
                init.visitMethodInsn(INVOKESTATIC, "org/kobol_lang/stdlib/KobolUuid", "nil", "()Ljava/util/UUID;", false)
                init.visitFieldInsn(PUTFIELD, name, javaIdent(f.name), "Ljava/util/UUID;")
            }
        }
        init.visitInsn(RETURN)
        init.visitMaxs(0, 0)
        init.visitEnd()

        // toString
        emitRecordToString(cw, name, rec)

        // Synthetic deep-copy method for value semantics (#23): `ADD buf TO list` (and MOVE/PUT)
        // must snapshot the buffer, not alias it — recursively, so nested records don't alias either.
        emitRecordCopy(cw, name, rec)
        emitSensitiveFieldMethods(cw, name, rec)
        emitJdbcValuesMethod(cw, name, rec)

        // Synthetic boolean predicate methods for each CONDITION (e.g. HighValue WHEN balance > 50000)
        emitRecordConditionMethods(cw, rec, outerName)

        cw.visitEnd()
        return cw.toByteArray()
    }

    private fun emitJdbcValuesMethod(
        cw: ClassWriter,
        owner: String,
        rec: RecordDecl,
    ) {
        val method = cw.visitMethod(
            ACC_PUBLIC,
            "__kobolJdbcValues",
            "()[Ljava/lang/Object;",
            null,
            null,
        )
        method.visitCode()
        method.visitLdcInsn(rec.fields.size)
        method.visitTypeInsn(ANEWARRAY, "java/lang/Object")
        rec.fields.forEachIndexed { index, field ->
            method.visitInsn(DUP)
            method.visitLdcInsn(index)
            method.visitVarInsn(ALOAD, 0)
            method.visitFieldInsn(
                GETFIELD,
                owner,
                javaIdent(field.name),
                jvmDescriptor(checker.toKobolType(field.type)),
            )
            boxValue(method, checker.toKobolType(field.type))
            method.visitInsn(AASTORE)
        }
        method.visitInsn(ARETURN)
        method.visitMaxs(0, 0)
        method.visitEnd()
    }

    private fun emitSensitiveFieldMethods(
        cw: ClassWriter,
        owner: String,
        rec: RecordDecl,
    ) {
        val sensitive = rec.fields.filter {
            it.type is TypeSpec.TextType &&
                (it.type.encryptedMechanism != null || it.type.encryptedAlg != null)
        }
        if (sensitive.isEmpty()) return

        emitSensitiveFieldMethod(cw, owner, sensitive, protect = true)
        emitSensitiveFieldMethod(cw, owner, sensitive, protect = false)
    }

    private fun emitSensitiveFieldMethod(
        cw: ClassWriter,
        owner: String,
        fields: List<FieldDecl>,
        protect: Boolean,
    ) {
        val method = cw.visitMethod(
            ACC_PUBLIC,
            if (protect) "__kobolProtectSensitiveFields" else "__kobolOpenSensitiveFields",
            "()V",
            null,
            null,
        )
        method.visitCode()
        if (fields.any {
                val type = it.type as TypeSpec.TextType
                type.encryptedMechanism == null && type.encryptedAlg != null
            }) {
            method.visitTypeInsn(NEW, "java/lang/IllegalStateException")
            method.visitInsn(DUP)
            method.visitLdcInsn(
                "Legacy algorithm-based sensitive persistence is not supported; use MECHANISM and KEY",
            )
            method.visitMethodInsn(
                INVOKESPECIAL,
                "java/lang/IllegalStateException",
                "<init>",
                "(Ljava/lang/String;)V",
                false,
            )
            method.visitInsn(ATHROW)
            method.visitMaxs(0, 0)
            method.visitEnd()
            return
        }
        for (field in fields) {
            val type = field.type as TypeSpec.TextType
            method.visitVarInsn(ALOAD, 0)
            method.visitFieldInsn(
                GETSTATIC,
                "org/kobol_lang/crypto/CryptoMechanism",
                type.encryptedMechanism!!.replace('-', '_'),
                "Lorg/kobol_lang/crypto/CryptoMechanism;",
            )
            method.visitFieldInsn(
                GETSTATIC,
                "org/kobol_lang/crypto/CryptoPolicy",
                (type.encryptionPolicy ?: "REQUIRE_HYBRID").replace('-', '_'),
                "Lorg/kobol_lang/crypto/CryptoPolicy;",
            )
            method.visitLdcInsn(type.encryptKey)
            method.visitVarInsn(ALOAD, 0)
            method.visitFieldInsn(
                GETFIELD,
                owner,
                javaIdent(field.name),
                "L$STRING;",
            )
            val purpose = (type.encryptionPurpose as Literal).value.toString()
            method.visitLdcInsn(purpose)
            method.visitMethodInsn(
                INVOKESTATIC,
                "org/kobol_lang/crypto/KobolCryptoRuntime",
                if (protect) "protect" else "open",
                "(Lorg/kobol_lang/crypto/CryptoMechanism;" +
                    "Lorg/kobol_lang/crypto/CryptoPolicy;" +
                    "Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)" +
                    "Ljava/lang/String;",
                false,
            )
            method.visitFieldInsn(
                PUTFIELD,
                owner,
                javaIdent(field.name),
                "L$STRING;",
            )
        }
        method.visitInsn(RETURN)
        method.visitMaxs(0, 0)
        method.visitEnd()
    }

    /**
     * Emit `public <Record> copy()` — a shallow clone (new instance, each field copied
     * across by value/reference). Records are mutable buffers, so appending one to a LIST
     * or assigning it must snapshot it; otherwise later mutation of the buffer is visible
     * through every stored reference (#23). Value semantics holds to ALL depths: a
     * record-typed field is itself recursively `copy()`d here (deep copy), so a clone shares
     * no buffer with the source at any level; scalars/String/BigDecimal are immutable → a
     * reference copy is already a value copy.
     */
    private fun emitRecordCopy(cw: ClassWriter, name: String, rec: RecordDecl) {
        val owner = name.substringBefore('$')           // program class (records nest flat under it)
        val m = cw.visitMethod(ACC_PUBLIC, "copy", "()L$name;", null, null)
        m.visitCode()
        m.visitTypeInsn(NEW, name)
        m.visitInsn(DUP)
        m.visitMethodInsn(INVOKESPECIAL, name, "<init>", "()V", false)
        m.visitVarInsn(ASTORE, 1)                       // local 1 = fresh instance
        for (f in rec.fields) {
            val ft   = checker.toKobolType(f.type)
            val desc = jvmDescriptor(ft)
            m.visitVarInsn(ALOAD, 1)                    // target
            m.visitVarInsn(ALOAD, 0)                    // this
            m.visitFieldInsn(GETFIELD, name, javaIdent(f.name), desc)   // value (records erase to Object)
            if (ft is KobolType.RecordRefType) {
                // Deep copy the nested record: snapshot it so the clone does not alias the source's
                // buffer. The field erases to Object — CHECKCAST to the concrete record class before
                // INVOKEVIRTUAL copy(). Guard null (uninitialized field) so copy stays null, no NPE.
                val recClass = "$owner\$${javaClass(ft.name)}"
                val skip = Label()
                m.visitInsn(DUP)
                m.visitJumpInsn(IFNULL, skip)           // null → leave null on stack, skip copy()
                m.visitTypeInsn(CHECKCAST, recClass)
                m.visitMethodInsn(INVOKEVIRTUAL, recClass, "copy", "()L$recClass;", false)
                m.visitLabel(skip)
            }
            m.visitFieldInsn(PUTFIELD, name, javaIdent(f.name), desc)
        }
        m.visitVarInsn(ALOAD, 1)
        m.visitInsn(ARETURN)
        m.visitMaxs(0, 0)
        m.visitEnd()
    }

    private fun emitRecordToString(cw: ClassWriter, className: String, rec: RecordDecl) {
        val mv = cw.visitMethod(ACC_PUBLIC, "toString", "()Ljava/lang/String;", null, null)
        mv.visitCode()

        // Build: "RecordName{field1=" + field1 + ", field2=" + field2 + "}"
        mv.visitTypeInsn(NEW, "java/lang/StringBuilder")
        mv.visitInsn(DUP)
        mv.visitMethodInsn(INVOKESPECIAL, "java/lang/StringBuilder", "<init>", "()V", false)

        val prefix = "${rec.name}{"
        mv.visitLdcInsn(prefix)
        appendString(mv)

        rec.fields.forEachIndexed { i, f ->
            if (i > 0) { mv.visitLdcInsn(", "); appendString(mv) }
            mv.visitLdcInsn("${f.name}="); appendString(mv)
            mv.visitVarInsn(ALOAD, 0)
            mv.visitFieldInsn(GETFIELD, className, javaIdent(f.name), jvmDescriptor(checker.toKobolType(f.type)))
            appendValue(mv, checker.toKobolType(f.type))
        }
        mv.visitLdcInsn("}")
        appendString(mv)
        mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/StringBuilder", "toString", "()Ljava/lang/String;", false)
        mv.visitInsn(ARETURN)
        mv.visitMaxs(0, 0)
        mv.visitEnd()
    }

    // -------------------------------------------------------------------------
    // Main program class
    // -------------------------------------------------------------------------

    private fun emitProgramClass(program: Program, outerName: String): ByteArray {
        val cw = ClassWriter(ClassWriter.COMPUTE_FRAMES)
        cw.visit(JVM_VERSION, ACC_PUBLIC or ACC_FINAL,
            outerName, null, "java/lang/Object", null)

        // SLF4J static logger field (if any LOG statements are present)
        if (emitsLog) {
            cw.visitField(ACC_PRIVATE or ACC_STATIC or ACC_FINAL,
                LOGGER_FIELD, "L$SLF4J_LOGGER;", null, null).visitEnd()
        }

        for (field in flowFields.values) {
            cw.visitField(
                ACC_PRIVATE or ACC_STATIC or ACC_FINAL,
                field,
                "Lorg/kobol_lang/flow/FlowDefinition;",
                null,
                null,
            ).visitEnd()
        }
        for (field in workflowFields.values) {
            cw.visitField(
                ACC_PRIVATE or ACC_STATIC or ACC_FINAL,
                field,
                "Lorg/kobol_lang/flow/WorkflowDefinition;",
                null,
                null,
            ).visitEnd()
        }
        for (field in jobFields.values) {
            cw.visitField(
                ACC_PRIVATE or ACC_STATIC or ACC_FINAL,
                field,
                "Lorg/kobol_lang/flow/JobDefinition;",
                null,
                null,
            ).visitEnd()
        }

        // Static fields for DATA section
        program.dataSection?.items?.forEach { item ->
            emitStaticField(cw, item, outerName)
        }

        // Single <clinit> for logger init + DATA field defaults.
        // Also initializes reference-type fields (LIST, MAP, TEXT) that have no explicit initializer.
        val dataItems = program.dataSection?.items ?: emptyList()
        val needsDefaultInit = { item: org.kobol_lang.parser.ast.DataItem ->
            val kt = if (item.type != null) checker.toKobolType(item.type) else null
            item.initializer == null && (kt is KobolType.ListType || kt is KobolType.MapType || kt is KobolType.TextType || kt is KobolType.RecordRefType || kt is KobolType.MoneyType || kt is KobolType.DecimalType || kt is KobolType.UuidType)
        }
        val needsClinit =
            emitsLog ||
                program.flows.isNotEmpty() ||
                jobProcedures.isNotEmpty() ||
                program.durableWorkflows.isNotEmpty() ||
                dataItems.any { it.initializer != null } ||
                dataItems.any(needsDefaultInit)
        if (needsClinit) {
            val clinit = cw.visitMethod(ACC_STATIC, "<clinit>", "()V", null, null)
            clinit.visitCode()
            if (emitsLog) {
                clinit.visitLdcInsn(Type.getType("L$outerName;"))
                clinit.visitMethodInsn(INVOKESTATIC, SLF4J_FACTORY, "getLogger",
                    "(Ljava/lang/Class;)L$SLF4J_LOGGER;", false)
                clinit.visitFieldInsn(PUTSTATIC, outerName, LOGGER_FIELD, "L$SLF4J_LOGGER;")
            }
            for (flow in program.flows) {
                emitFlowDefinition(clinit, flow, flowFields.getValue(flow.name.uppercase()), outerName)
            }
            for (procedure in jobProcedures) {
                emitJobDefinition(
                    clinit,
                    procedure,
                    jobFields.getValue(procedure.name),
                    outerName,
                )
            }
            program.durableWorkflows.forEach { workflow ->
                emitWorkflowDefinition(
                    clinit,
                    workflow,
                    workflowFields.getValue(workflow.name.uppercase()),
                    outerName,
                )
            }
            val dummyPos = org.kobol_lang.lexer.SourcePosition("<clinit>", 0, 0)
            val dummyProc = org.kobol_lang.parser.ast.ProcedureDecl("<clinit>", emptyList(), null, emptyList(), dummyPos)
            val ctx = MethodContext(clinit, outerName, dummyProc)
            dataItems.forEach { item ->
                val kType = if (item.type != null) checker.toKobolType(item.type)
                            else item.initializer?.let { inferExprType(it) } ?: KobolType.TextType(null)
                if (item.initializer != null) {
                    emitDataInitializer(ctx, item)   // F7: shared with the main() prologue
                } else {
                    // Spec defaults: TEXT → "", LIST → new ArrayList<>(), MAP → new LinkedHashMap<>()
                    when (kType) {
                        is KobolType.TextType -> {
                            clinit.visitLdcInsn("")
                            clinit.visitFieldInsn(PUTSTATIC, outerName, javaIdent(item.name), "Ljava/lang/String;")
                        }
                        is KobolType.ListType -> {
                            clinit.visitTypeInsn(NEW, ARRAYLIST)
                            clinit.visitInsn(DUP)
                            clinit.visitMethodInsn(INVOKESPECIAL, ARRAYLIST, "<init>", "()V", false)
                            clinit.visitFieldInsn(PUTSTATIC, outerName, javaIdent(item.name), "Ljava/util/List;")
                        }
                        is KobolType.MapType -> {
                            clinit.visitTypeInsn(NEW, LINKEDHASHMAP)
                            clinit.visitInsn(DUP)
                            clinit.visitMethodInsn(INVOKESPECIAL, LINKEDHASHMAP, "<init>", "()V", false)
                            clinit.visitFieldInsn(PUTSTATIC, outerName, javaIdent(item.name), "Ljava/util/Map;")
                        }
                        is KobolType.RecordRefType -> {
                            // Record-typed DATA item without initializer → default-construct it
                            // (its no-arg ctor zero-inits MONEY/DECIMAL→ZERO, TEXT→"") so field
                            // access like MOVE 0 TO summary.total-count does not NPE.
                            val recClass = "$outerName\$${javaClass(kType.name)}"
                            clinit.visitTypeInsn(NEW, recClass)
                            clinit.visitInsn(DUP)
                            clinit.visitMethodInsn(INVOKESPECIAL, recClass, "<init>", "()V", false)
                            clinit.visitFieldInsn(PUTSTATIC, outerName, javaIdent(item.name), recDesc(outerName, kType))
                        }
                        is KobolType.MoneyType, is KobolType.DecimalType -> {
                            // Spec §6: MONEY/DECIMAL default to 0. A top-level field of these
                            // types with no initializer would otherwise fall to the JVM `null`
                            // below and NPE on first use. Match the record no-arg ctor exactly
                            // (see emitRecordClass: BigDecimal.ZERO) so top-level and record-field
                            // zeros are identical.
                            clinit.visitFieldInsn(GETSTATIC, BIGDECIMAL, "ZERO", "L$BIGDECIMAL;")
                            clinit.visitFieldInsn(PUTSTATIC, outerName, javaIdent(item.name), "L$BIGDECIMAL;")
                        }
                        is KobolType.UuidType -> {
                            // Spec §6: UUID defaults to the Nil UUID. Same null-landmine class
                            // as MONEY/DECIMAL above; match the record ctor (KobolUuid.nil()).
                            clinit.visitMethodInsn(INVOKESTATIC, "org/kobol_lang/stdlib/KobolUuid", "nil", "()Ljava/util/UUID;", false)
                            clinit.visitFieldInsn(PUTSTATIC, outerName, javaIdent(item.name), "Ljava/util/UUID;")
                        }
                        else -> { /* JVM default (0, false, null) matches Kobol defaults */ }
                    }
                }
            }
            clinit.visitInsn(RETURN)
            clinit.visitMaxs(0, 0)
            clinit.visitEnd()
        }

        // Static fields for CONFIG section (env-var-backed, loaded in main())
        program.configSection?.items?.forEach { item ->
            emitConfigField(cw, item, outerName)
        }

        // Static methods for each PROCEDURE
        // A procedure is exported (public static) if:
        //   a) it is listed in the MODULE block's EXPORT declarations, OR
        //   b) it was declared directly with the EXPORT PROCEDURE prefix.
        val exportedNames: Set<String> = program.moduleDecl?.exports?.map { it.name }?.toSet() ?: emptySet()
        for (proc in program.procedures) {
            val isExported = proc.exported || proc.name in exportedNames
            emitProcedure(cw, proc, outerName, isExported)
        }
        for (proc in jobProcedures) emitJobBridge(cw, proc, outerName)
        program.durableWorkflows.forEachIndexed { index, workflow ->
            emitWorkflowHandler(cw, workflow, index, outerName)
        }

        // Emit pending synthetic concurrent-branch methods
        for ((methodName, owner, stmts) in pendingSyntheticMethods) {
            emitSyntheticBranchMethod(cw, methodName, owner, stmts)
        }
        for ((methodName, owner, statement, captures) in pendingTransactionMethods) {
            emitSyntheticTransactionMethod(cw, methodName, owner, statement, captures)
        }
        for ((methodName, owner, statement, captures) in pendingConsumerMethods) {
            emitSyntheticConsumerMethod(cw, methodName, owner, statement, captures)
        }
        for ((methodName, owner, statement) in pendingResilienceMethods) {
            emitSyntheticResilienceMethod(cw, methodName, owner, statement)
        }
        // Emit pending PARALLEL FOR EACH body methods
        for ((methodName, owner, pair) in pendingSyntheticParallelMethods) {
            emitSyntheticParallelBodyMethod(cw, methodName, owner, pair.first, pair.second)
        }
        // Emit pending endpoint handler methods (GROUP 12)
        for ((owner, proc, ep, captures) in pendingEndpoints) {
            emitEndpointMethodNow(cw, owner, proc, ep, captures)
        }

        // Emit test methods (regular TEST blocks + TABLE TEST rows)
        for (test in program.tests) emitTestMethod(cw, test, outerName)
        for (tt in program.tableTests) {
            for (rowIdx in tt.rows.indices) emitTableTestRowMethod(cw, tt, rowIdx, outerName)
        }
        // Emit runAll() to execute all tests and produce JUnit XML
        if (program.tests.isNotEmpty() || program.tableTests.isNotEmpty()) {
            emitRunAllTests(cw, program, outerName)
        }

        // main(String[]) entry point
        val mainProc = program.procedures.find { it.name == "MAIN" }
        emitMainEntry(cw, outerName, program, mainProc)

        cw.visitEnd()
        return cw.toByteArray()
    }

    private fun emitFlowDefinition(
        mv: MethodVisitor,
        flow: FlowDecl,
        fieldName: String,
        outerName: String,
    ) {
        mv.visitLdcInsn(flow.name)
        mv.visitMethodInsn(
            INVOKESTATIC,
            "org/kobol_lang/flow/KobolFlow",
            "flow",
            "(Ljava/lang/String;)Lorg/kobol_lang/flow/FlowBuilder;",
            false,
        )

        val initial = flow.initialState
            ?: throw IllegalStateException("Flow '${flow.name}' has no initial state after validation")
        mv.visitLdcInsn(initial)
        mv.visitMethodInsn(
            INVOKEVIRTUAL,
            "org/kobol_lang/flow/FlowBuilder",
            "initial",
            "(Ljava/lang/String;)Lorg/kobol_lang/flow/FlowBuilder;",
            false,
        )

        for (state in flow.states.filter { !it.initial && !it.final }) {
            mv.visitLdcInsn(state.name)
            mv.visitMethodInsn(
                INVOKEVIRTUAL,
                "org/kobol_lang/flow/FlowBuilder",
                "state",
                "(Ljava/lang/String;)Lorg/kobol_lang/flow/FlowBuilder;",
                false,
            )
        }
        for (state in flow.states.filter { it.final }) {
            mv.visitLdcInsn(state.name)
            mv.visitMethodInsn(
                INVOKEVIRTUAL,
                "org/kobol_lang/flow/FlowBuilder",
                "finalState",
                "(Ljava/lang/String;)Lorg/kobol_lang/flow/FlowBuilder;",
                false,
            )
        }
        for (transition in flow.transitions) {
            mv.visitLdcInsn(transition.source)
            mv.visitLdcInsn(transition.event)
            mv.visitLdcInsn(transition.target)
            mv.visitMethodInsn(
                INVOKEVIRTUAL,
                "org/kobol_lang/flow/FlowBuilder",
                "on",
                "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Lorg/kobol_lang/flow/FlowBuilder;",
                false,
            )
        }
        mv.visitMethodInsn(
            INVOKEVIRTUAL,
            "org/kobol_lang/flow/FlowBuilder",
            "build",
            "()Lorg/kobol_lang/flow/FlowDefinition;",
            false,
        )
        mv.visitFieldInsn(
            PUTSTATIC,
            outerName,
            fieldName,
            "Lorg/kobol_lang/flow/FlowDefinition;",
        )
    }

    private fun emitStaticField(cw: ClassWriter, item: DataItem, owner: String) {
        val kType = if (item.type != null) checker.toKobolType(item.type)
                    else item.initializer?.let { inferExprType(it) } ?: KobolType.TextType(null)
        val desc  = recDesc(owner, kType)
        cw.visitField(ACC_PRIVATE or ACC_STATIC, javaIdent(item.name), desc, null, null).visitEnd()
    }

    /**
     * Emit a DATA item's explicit initializer as `<expr> → PUTSTATIC field` (F7). Shared by the
     * two phases that run initializers: the `<clinit>` (at class load) and the `main()` prologue
     * (re-run AFTER the CONFIG section is loaded, so a config-referencing initializer resolves).
     * The phases differ only in WHEN they run — not in HOW a field is initialized — so the emit is
     * identical and lives here once. `ctx.mv`/`ctx.owner` carry the phase's visitor + owner.
     * Caller guarantees `item.initializer != null`.
     */
    private fun emitDataInitializer(ctx: MethodContext, item: DataItem) {
        val init  = item.initializer!!
        val kType = if (item.type != null) checker.toKobolType(item.type) else inferExprType(init)
        emitExpr(ctx, init)
        if (kType is KobolType.MoneyType || kType is KobolType.DecimalType)
            coerceToDecimalIfNeeded(ctx.mv, inferExprType(init))
        else
            coerceIntToTarget(ctx.mv, inferExprType(init), kType)
        ctx.mv.visitFieldInsn(PUTSTATIC, ctx.owner, javaIdent(item.name), recDesc(ctx.owner, kType))
    }

    // -------------------------------------------------------------------------
    // Static initializer  (<clinit>) for DATA defaults
    // -------------------------------------------------------------------------
    // We emit field initialisation in a class-level MethodContext (clinit).
    // For simplicity, static field defaults are handled per-field in a separate
    // pass (we use a lazy approach: emit the clinit at the end after collecting all fields).

    // -------------------------------------------------------------------------
    // PROCEDURE → private static method
    // -------------------------------------------------------------------------

    private fun emitProcedure(cw: ClassWriter, proc: ProcedureDecl, owner: String, isExported: Boolean = false) {
        if (proc.isAsync) {
            emitAsyncProcedure(cw, proc, owner, isExported)
            return
        }
        val retDesc = if (proc.returnType != null) recDesc(owner, checker.toKobolType(proc.returnType)) else "V"
        val paramDescs = proc.params.joinToString("") { recDesc(owner, checker.toKobolType(it.type)) }
        val desc = "($paramDescs)$retDesc"

        val access = if (isExported) ACC_PUBLIC or ACC_STATIC else ACC_PRIVATE or ACC_STATIC
        val mv = cw.visitMethod(access, javaIdent(proc.name), desc, null, null)
        mv.visitCode()

        val ctx = MethodContext(mv, owner, proc)
        // Register params as locals — long (INTEGER) occupies 2 JVM slots
        var slot = 0
        for (p in proc.params) {
            val kobolType = checker.toKobolType(p.type)
            ctx.defineLocal(p.name, kobolType, slot)
            slot += if (kobolType is KobolType.IntegerType) 2 else 1
        }

        emitBlock(ctx, proc.body)

        if (proc.returnType == null) mv.visitInsn(RETURN)
        try {
            mv.visitMaxs(0, 0)
        } catch (e: Exception) {
            throw RuntimeException("ASM frame error in procedure '${proc.name}'", e)
        }
        mv.visitEnd()
    }

    /**
     * Emit an ASYNC PROCEDURE as three JVM methods:
     *  1. `__asyncBody_<name>(params)RetType`  — the actual body
     *  2. `__asyncRunnable_<name>(params, CompletableFuture)V`  — wraps body; completes/completeExceptionally
     *  3. `<name>(params)CompletableFuture`  — creates CF, starts virtual thread, returns CF
     */
    private fun emitAsyncProcedure(cw: ClassWriter, proc: ProcedureDecl, owner: String, isExported: Boolean) {
        val bodyRetDesc  = if (proc.returnType != null) recDesc(owner, checker.toKobolType(proc.returnType)) else "V"
        val paramDescs   = proc.params.joinToString("") { recDesc(owner, checker.toKobolType(it.type)) }

        // ---------- 1. Body method ----------
        val bodyName = "__asyncBody_${javaIdent(proc.name)}"
        run {
            val mv = cw.visitMethod(ACC_PRIVATE or ACC_STATIC or ACC_SYNTHETIC,
                bodyName, "($paramDescs)$bodyRetDesc", null, null)
            mv.visitCode()
            val ctx = MethodContext(mv, owner, proc)
            proc.params.forEachIndexed { i, p -> ctx.defineLocal(p.name, checker.toKobolType(p.type), i) }
            emitBlock(ctx, proc.body)
            if (proc.returnType == null) mv.visitInsn(RETURN)
            mv.visitMaxs(0, 0)
            mv.visitEnd()
        }

        // ---------- 2. Runnable wrapper method: (params, CompletableFuture)V ----------
        val runnableName = "__asyncRunnable_${javaIdent(proc.name)}"
        val cfDesc = "L$COMPLETABLE_FUTURE;"
        run {
            val wrapDesc = "($paramDescs${cfDesc})V"
            val mv = cw.visitMethod(ACC_PRIVATE or ACC_STATIC or ACC_SYNTHETIC,
                runnableName, wrapDesc, null, null)
            mv.visitCode()

            // Slots: 0..n-1 = params, n = CompletableFuture (wide params take 2 slots)
            val paramTypes = proc.params.map { checker.toKobolType(it.type) }
            var cfSlot = 0
            paramTypes.forEach { t -> cfSlot += if (isWide(t)) 2 else 1 }

            val lTry   = Label(); val lEnd  = Label()
            val lCatch = Label()
            mv.visitTryCatchBlock(lTry, lEnd, lCatch, "java/lang/Throwable")
            mv.visitLabel(lTry)

            // Call the body method
            paramTypes.forEachIndexed { i, t ->
                val slot = paramTypes.take(i).map { t2 -> if (isWide(t2)) 2 else 1 }.sum()
                loadLocal(mv, t, slot)
            }
            mv.visitMethodInsn(INVOKESTATIC, owner, bodyName, "($paramDescs)$bodyRetDesc", false)

            // Complete the future. The body result is already on the stack; box it FIRST,
            // THEN load the CompletableFuture and SWAP so the receiver sits under the arg.
            // (Loading the CF before boxing made boxValue operate on the CF, not the result
            // → VerifyError once executed — see F19.) Boxed value is always category-1, so
            // SWAP with the (category-1) CF reference is valid.
            if (proc.returnType != null) {
                val retKType = checker.toKobolType(proc.returnType)
                boxValue(mv, retKType)            // result -> boxed (category-1 ref)
                mv.visitVarInsn(ALOAD, cfSlot)    // ..., boxed, CF
                mv.visitInsn(SWAP)                // ..., CF, boxed
                mv.visitMethodInsn(INVOKEVIRTUAL, COMPLETABLE_FUTURE, "complete",
                    "(Ljava/lang/Object;)Z", false)
                mv.visitInsn(POP)
            } else {
                mv.visitVarInsn(ALOAD, cfSlot)
                mv.visitInsn(ACONST_NULL)
                mv.visitMethodInsn(INVOKEVIRTUAL, COMPLETABLE_FUTURE, "complete",
                    "(Ljava/lang/Object;)Z", false)
                mv.visitInsn(POP)
            }
            mv.visitLabel(lEnd)
            mv.visitInsn(RETURN)

            // Catch: completeExceptionally
            mv.visitLabel(lCatch)
            mv.visitVarInsn(ALOAD, cfSlot)
            mv.visitInsn(SWAP)
            mv.visitMethodInsn(INVOKEVIRTUAL, COMPLETABLE_FUTURE, "completeExceptionally",
                "(Ljava/lang/Throwable;)Z", false)
            mv.visitInsn(POP)
            mv.visitInsn(RETURN)
            mv.visitMaxs(0, 0)
            mv.visitEnd()
        }

        // ---------- 3. Public entry method: (params)CompletableFuture ----------
        val access = if (isExported) ACC_PUBLIC or ACC_STATIC else ACC_PRIVATE or ACC_STATIC
        run {
            val mv = cw.visitMethod(access, javaIdent(proc.name),
                "($paramDescs)L$COMPLETABLE_FUTURE;", null, null)
            mv.visitCode()

            // new CompletableFuture()
            mv.visitTypeInsn(NEW, COMPLETABLE_FUTURE)
            mv.visitInsn(DUP)
            mv.visitMethodInsn(INVOKESPECIAL, COMPLETABLE_FUTURE, "<init>", "()V", false)
            val paramTypes = proc.params.map { checker.toKobolType(it.type) }
            val cfLocalSlot = paramTypes.map { t -> if (isWide(t)) 2 else 1 }.sum()
            mv.visitVarInsn(ASTORE, cfLocalSlot)

            // Build capturing Runnable via LambdaMetafactory
            val bsm = Handle(H_INVOKESTATIC,
                "java/lang/invoke/LambdaMetafactory", "metafactory",
                "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;" +
                "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodType;" +
                "Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)" +
                "Ljava/lang/invoke/CallSite;", false)

            // Load all params + CF onto stack (captured args for invokedynamic)
            paramTypes.forEachIndexed { i, t ->
                val slot = paramTypes.take(i).map { t2 -> if (isWide(t2)) 2 else 1 }.sum()
                loadLocal(mv, t, slot)
            }
            mv.visitVarInsn(ALOAD, cfLocalSlot)

            val captureDesc = "($paramDescs${cfDesc})Ljava/lang/Runnable;"
            mv.visitInvokeDynamicInsn(
                "run", captureDesc, bsm,
                Type.getType("()V"),
                Handle(H_INVOKESTATIC, owner, runnableName, "($paramDescs${cfDesc})V", false),
                Type.getType("()V")
            )

            // Start virtual thread
            mv.visitMethodInsn(INVOKESTATIC, KOBOL_CONCURRENT, "startVirtual",
                "(Ljava/lang/Runnable;)V", false)

            mv.visitVarInsn(ALOAD, cfLocalSlot)
            mv.visitInsn(ARETURN)
            mv.visitMaxs(0, 0)
            mv.visitEnd()
        }
    }

    private fun emitMainEntry(cw: ClassWriter, owner: String, program: Program, mainProc: ProcedureDecl?) {
        val mv = cw.visitMethod(ACC_PUBLIC or ACC_STATIC, "main", "([Ljava/lang/String;)V", null, null)
        mv.visitCode()

        // Emit static field initialisers for DATA section items that have a default value.
        // Use a lightweight synthetic MethodContext so we can reuse emitExpr / emitLiteral.
        val syntheticProc = ProcedureDecl("__main__", emptyList(), null, emptyList(), program.pos)
        val ctx = MethodContext(mv, owner, syntheticProc)

        // Capture argv for ACCEPT ... FROM ARGUMENT (spec §27.1), readable from any procedure.
        mv.visitVarInsn(ALOAD, 0)
        mv.visitMethodInsn(INVOKESTATIC, "org/kobol_lang/runtime/KobolEnv", "setArgs", "([Ljava/lang/String;)V", false)

        // Load CONFIG section values from env / .env file (before DATA defaults
        // so DATA initializers can reference config values if needed).
        program.configSection?.items?.forEach { item ->
            emitConfigLoad(ctx, item, owner)
        }

        program.dataSection?.items?.forEach { item ->
            if (item.initializer != null) emitDataInitializer(ctx, item)   // F7: shared with <clinit>
        }

        if (mainProc != null) {
            mv.visitMethodInsn(INVOKESTATIC, owner, javaIdent(mainProc.name),
                "()" + if (mainProc.returnType != null) jvmDescriptor(checker.toKobolType(mainProc.returnType)) else "V", false)
        }
        mv.visitInsn(RETURN)
        mv.visitMaxs(0, 0)
        mv.visitEnd()
    }

    // -------------------------------------------------------------------------
    // Statement emission
    // -------------------------------------------------------------------------

    internal fun emitBlock(ctx: MethodContext, stmts: List<Statement>) {
        stmts.forEach { emitStatement(ctx, it) }
    }

    internal fun emitStatement(ctx: MethodContext, stmt: Statement) {
        val mv = ctx.mv
        when (stmt) {
            is AcceptStatement   -> emitAccept(ctx, stmt)
            is DisplayStatement  -> emitDisplay(ctx, stmt)
            is ComputeStatement  -> emitCompute(ctx, stmt)
            is LocalVarDecl      -> emitLocalVarDecl(ctx, stmt)
            is MoveStatement     -> emitMove(ctx, stmt)
            is MapPutStatement   -> emitMapPut(ctx, stmt)
            is MapGetStatement   -> emitMapGet(ctx, stmt)
            is AddStatement      -> emitArith(ctx, stmt.target, "+", stmt.operand, stmt.giving)
            is SubtractStatement -> emitArith(ctx, stmt.from, "-", stmt.operand, stmt.giving)
            is MultiplyStatement -> emitArith(ctx, stmt.right, "*", stmt.left, stmt.giving)
            is DivideStatement   -> emitArith(ctx, stmt.into, "/", stmt.divisor, stmt.giving, stmt.dividingMode)
            is PerformStatement  -> emitPerform(ctx, stmt)
            is CallStatement     -> emitCall(ctx, stmt)
            is IfStatement       -> emitIf(ctx, stmt)
            is WhileStatement    -> emitWhile(ctx, stmt)
            is ForEachStatement  -> emitForEach(ctx, stmt)
            is ParallelForEachStatement -> emitParallelForEach(ctx, stmt)
            is RepeatStatement   -> emitRepeat(ctx, stmt)
            is TryStatement      -> emitTry(ctx, stmt)
            is ReturnStatement   -> emitReturn(ctx, stmt)
            is StopRunStatement  -> emitStopRun(ctx, stmt)
            is RaiseStatement    -> emitRaise(ctx, stmt)
            is LogStatement      -> emitLog(ctx, stmt)
            is ConcurrentBlock   -> emitConcurrentBlock(ctx, stmt)
            is ValidateStatement -> emitValidate(ctx, stmt)
            is MatchStatement    -> emitMatch(ctx, stmt)
            is SleepStatement    -> emitSleep(ctx, stmt)
            is AssertStatement   -> emitAssert(ctx, stmt)
            is AssertRaisesStatement -> emitAssertRaises(ctx, stmt)
            is MockStatement     -> emitMock(ctx, stmt)
            is HttpCallStatement -> emitHttpCall(ctx, stmt)
            is JdbcConnectStatement    -> emitJdbcConnect(ctx, stmt)
            is JdbcQueryStatement      -> emitJdbcQuery(ctx, stmt)
            is JdbcExecuteStatement    -> emitJdbcExecute(ctx, stmt)
            is JdbcDisconnectStatement -> emitJdbcDisconnect(ctx.mv)
            is ServerStatement   -> emitServer(ctx, stmt)
            is RespondStatement  -> emitRespond(ctx, stmt)
            is OpenStatement  -> emitOpen(ctx, stmt)
            is CryptoFileStatement -> emitCryptoFile(ctx, stmt)
            is WriteStatement -> emitWrite(ctx, stmt)
            is CloseStatement -> emitClose(ctx, stmt)
            is ReadStatement  -> {
                // READ ... INTO is not yet wired; FOR EACH over a file is the
                // supported sequential-read path. Left as a no-op for now.
            }
            is WriteJsonStatement -> {
                val JSON_OWN = "org/kobol_lang/stdlib/KobolJson"
                val mv = ctx.mv
                emitExpr(ctx, stmt.value)
                when (inferExprType(stmt.value)) {
                    is KobolType.IntegerType ->
                        mv.visitMethodInsn(INVOKESTATIC, "java/lang/Long",    "valueOf", "(J)Ljava/lang/Long;",     false)
                    is KobolType.BooleanType ->
                        mv.visitMethodInsn(INVOKESTATIC, "java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;", false)
                    else -> {}
                }
                emitExpr(ctx, stmt.filepath)
                val methodName = if (stmt.pretty) "writePrettyToFile" else "writeToFile"
                mv.visitMethodInsn(INVOKESTATIC, JSON_OWN, methodName, "(Ljava/lang/Object;Ljava/lang/String;)V", false)
            }
            is WriteXmlStatement -> {
                val XML_OWN = "org/kobol_lang/stdlib/KobolXml"
                val mv = ctx.mv
                emitExpr(ctx, stmt.value)
                when (inferExprType(stmt.value)) {
                    is KobolType.IntegerType ->
                        mv.visitMethodInsn(INVOKESTATIC, "java/lang/Long",    "valueOf", "(J)Ljava/lang/Long;",     false)
                    is KobolType.BooleanType ->
                        mv.visitMethodInsn(INVOKESTATIC, "java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;", false)
                    else -> {}
                }
                emitExpr(ctx, stmt.filepath)
                if (stmt.rootName != null) {
                    // §30.1 ROOT "name" — explicit root tag via writeWithRoot(value, path, root, pretty).
                    emitExpr(ctx, stmt.rootName)
                    mv.visitInsn(if (stmt.pretty) ICONST_1 else ICONST_0)
                    mv.visitMethodInsn(INVOKESTATIC, XML_OWN, "writeWithRoot", "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;Z)V", false)
                } else {
                    val methodName = if (stmt.pretty) "writePrettyToFile" else "writeToFile"
                    mv.visitMethodInsn(INVOKESTATIC, XML_OWN, methodName, "(Ljava/lang/Object;Ljava/lang/String;)V", false)
                }
            }
            is ParseJsonStatement -> {
                val JSON_OWN = "org/kobol_lang/stdlib/KobolJson"
                val mv = ctx.mv
                if (stmt.asList) {
                    // PARSE JSON ... AS LIST: call parseJsonArray(json) → ArrayList, then store
                    emitExpr(ctx, stmt.source)
                    val method = if (stmt.fromFile) "parseFileArray" else "parseJsonArray"
                    mv.visitMethodInsn(INVOKESTATIC, JSON_OWN, method, "(Ljava/lang/String;)Ljava/util/ArrayList;", false)
                    emitStore(ctx, stmt.into)
                } else {
                    loadRef(ctx, stmt.into)
                    emitExpr(ctx, stmt.source)
                    val method = if (stmt.fromFile) "parseFileInto" else "parseInto"
                    mv.visitMethodInsn(INVOKESTATIC, JSON_OWN, method, "(Ljava/lang/Object;Ljava/lang/String;)V", false)
                }
            }
            is ParseXmlStatement -> {
                val XML_OWN = "org/kobol_lang/stdlib/KobolXml"
                val mv = ctx.mv
                if (stmt.asList) {
                    emitExpr(ctx, stmt.source)
                    val method = if (stmt.fromFile) "parseFileElements" else "parseXmlElements"
                    mv.visitMethodInsn(INVOKESTATIC, XML_OWN, method, "(Ljava/lang/String;)Ljava/util/ArrayList;", false)
                    emitStore(ctx, stmt.into)
                } else if (stmt.namespaces.isNotEmpty()) {
                    // §30.3 — load target, source, then a String[] of declared namespace URIs.
                    loadRef(ctx, stmt.into)
                    emitExpr(ctx, stmt.source)
                    mv.visitLdcInsn(stmt.namespaces.size)
                    mv.visitTypeInsn(ANEWARRAY, "java/lang/String")
                    stmt.namespaces.forEachIndexed { i, (_, uriExpr) ->
                        mv.visitInsn(DUP)
                        mv.visitLdcInsn(i)
                        emitExprAsString(ctx, uriExpr)
                        mv.visitInsn(AASTORE)
                    }
                    val method = if (stmt.fromFile) "parseFileIntoNamespaces" else "parseIntoNamespaces"
                    mv.visitMethodInsn(INVOKESTATIC, XML_OWN, method, "(Ljava/lang/Object;Ljava/lang/String;[Ljava/lang/String;)V", false)
                } else {
                    loadRef(ctx, stmt.into)
                    emitExpr(ctx, stmt.source)
                    val method = if (stmt.fromFile) "parseFileInto" else "parseInto"
                    mv.visitMethodInsn(INVOKESTATIC, XML_OWN, method, "(Ljava/lang/Object;Ljava/lang/String;)V", false)
                }
            }
            is WithPrecisionStatement -> emitWithPrecision(ctx, stmt)
            is RoundStatement         -> emitRound(ctx, stmt)
            is AwaitStatement -> emitAwait(ctx, stmt)
            is WaitForEventStatement -> {
                emitExpr(ctx, stmt.event)
                ctx.mv.visitMethodInsn(
                    INVOKESTATIC,
                    "org/kobol_lang/flow/WorkflowDecision",
                    "waitFor",
                    "(Ljava/lang/String;)Lorg/kobol_lang/flow/WorkflowDecision;",
                    false,
                )
                ctx.mv.visitInsn(ARETURN)
            }
            is StartFlowStatement -> emitStartFlow(ctx, stmt)
            is SendEventStatement -> emitSendEvent(ctx, stmt)
            is StartJobStatement -> emitStartJob(ctx, stmt)
            is ScheduleJobStatement -> emitScheduleJob(ctx, stmt)
            is EvaluatePolicyStatement -> emitEvaluatePolicy(ctx, stmt)
            is WithOperationStatement -> emitWithOperation(ctx, stmt)
            is RecordMetricStatement -> emitRecordMetric(ctx, stmt)
            is CheckHealthStatement -> emitCheckHealth(ctx, stmt)
            is WriteAuditStatement -> emitWriteAudit(ctx, stmt)
            is TransactionStatement -> emitTransaction(ctx, stmt)
            is PublishMessageStatement -> emitPublishMessage(ctx, stmt)
            is ConsumeMessageStatement -> emitConsumeMessage(ctx, stmt)
            is RetryMessageStatement -> emitRetryMessage(ctx)
            is RejectMessageStatement -> emitRejectMessage(ctx)
            is AuthenticateTokenStatement -> emitAuthenticateToken(ctx, stmt)
            is GenerateOpenApiStatement -> emitGenerateOpenApi(ctx, stmt)
            is RequireScopeStatement -> emitRequireScope(ctx, stmt)
            is CheckCorsStatement -> emitCheckCors(ctx, stmt)
            is ResilienceBlockStatement -> emitResilienceBlock(ctx, stmt)

            // ── Group 13: NoSQL document store ─────────────────────────────
            is NoSqlConnectStatement    -> emitNoSqlConnect(ctx, stmt)
            is NoSqlDisconnectStatement -> ctx.mv.visitMethodInsn(INVOKESTATIC, KOBOL_MONGO, "disconnect", "()V", false)
            is NoSqlFindStatement       -> emitNoSqlFind(ctx, stmt)
            is NoSqlSaveStatement       -> emitNoSqlSave(ctx, stmt)
            is NoSqlDeleteStatement     -> emitNoSqlDelete(ctx, stmt)
            is NoSqlCountStatement      -> emitNoSqlCount(ctx, stmt)
            is SaveRecordStatement      -> emitSaveRecord(ctx, stmt)
            is FindRecordStatement      -> emitFindRecord(ctx, stmt)
            is DeleteRecordStatement    -> emitDeleteRecord(ctx, stmt)

            // ── Group 14: Cache / key-value store ──────────────────────────
            is CacheConnectStatement    -> {
                emitExpr(ctx, stmt.url)
                ctx.mv.visitMethodInsn(INVOKESTATIC, KOBOL_REDIS, "connect", "(Ljava/lang/String;)V", false)
            }
            is CacheDisconnectStatement -> ctx.mv.visitMethodInsn(INVOKESTATIC, KOBOL_REDIS, "disconnect", "()V", false)
            is CacheGetStatement        -> emitCacheGet(ctx, stmt)
            is CacheSetStatement        -> emitCacheSet(ctx, stmt)
            is CacheDeleteStatement     -> {
                emitExpr(ctx, stmt.key)
                ctx.mv.visitMethodInsn(INVOKESTATIC, KOBOL_REDIS, "delete", "(Ljava/lang/String;)J", false)
                ctx.mv.visitInsn(POP2)
            }
            is CacheExistsStatement     -> emitCacheExists(ctx, stmt)
        }
    }

    // KobolType → JVM descriptor. Delegates to the shared `semantic` mapper so the descriptor a
    // CALL argument is scored against (type checker) matches the one emitted here (F14, P1).
    internal fun jvmDescriptor(type: KobolType): String =
        if (type is KobolType.JavaObjectType && type.ownerName != null) {
            val owner = importAliasMap[type.ownerName.uppercase()]
                ?: type.ownerName.takeIf { "." in it }?.replace('.', '/')
            owner?.let { "L$it;" } ?: org.kobol_lang.semantic.kobolDescriptor(type)
        } else {
            org.kobol_lang.semantic.kobolDescriptor(type)
        }

    internal fun recDesc(owner: String, type: KobolType): String = when (type) {
        is KobolType.RecordRefType -> "L$owner\$${javaClass(type.name)};"
        else -> jvmDescriptor(type)
    }

    internal fun isWide(type: KobolType) = type is KobolType.IntegerType

    internal fun loadLocal(mv: MethodVisitor, type: KobolType, slot: Int) = when {
        type is KobolType.IntegerType -> mv.visitVarInsn(LLOAD, slot)
        type is KobolType.SmallIntType || type is KobolType.BooleanType -> mv.visitVarInsn(ILOAD, slot)
        else -> mv.visitVarInsn(ALOAD, slot)
    }

    internal fun storeLocal(mv: MethodVisitor, type: KobolType, slot: Int) = when {
        type is KobolType.IntegerType -> mv.visitVarInsn(LSTORE, slot)
        type is KobolType.SmallIntType || type is KobolType.BooleanType -> mv.visitVarInsn(ISTORE, slot)
        else -> mv.visitVarInsn(ASTORE, slot)
    }

    internal fun popValue(mv: MethodVisitor, type: KobolType) =
        if (isWide(type)) mv.visitInsn(POP2) else mv.visitInsn(POP)

    /** Box a JVM primitive (long → Long, int/boolean → Integer/Boolean) to Object. Object types are left as-is. */
    internal fun boxValue(mv: MethodVisitor, type: KobolType) {
        when (type) {
            is KobolType.IntegerType  -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Long", "valueOf", "(J)Ljava/lang/Long;", false)
            is KobolType.SmallIntType -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false)
            is KobolType.BooleanType  -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;", false)
            else -> {} // already reference type
        }
    }

    internal fun castFromObject(mv: MethodVisitor, type: KobolType, owner: String? = null) {
        val desc = when (type) {
            is KobolType.IntegerType -> "java/lang/Long"
            is KobolType.SmallIntType -> "java/lang/Integer"
            is KobolType.BooleanType -> "java/lang/Boolean"
            is KobolType.TextType -> STRING
            is KobolType.BytesType -> "[B"
            is KobolType.DecimalType, is KobolType.MoneyType -> BIGDECIMAL
            is KobolType.DateType -> LOCALDATE
            is KobolType.ListType -> ARRAYLIST
            is KobolType.JavaObjectType -> {
                val internalName = type.ownerName?.let {
                    org.kobol_lang.semantic.resolveInteropOwner(it.split("."), importAliasMap)
                }
                if (internalName != null) mv.visitTypeInsn(CHECKCAST, internalName)
                return
            }
            is KobolType.RecordRefType -> {
                val innerClass = owner?.let { "$it\$${javaClass(type.name)}" }
                if (innerClass != null) { mv.visitTypeInsn(CHECKCAST, innerClass); return }
                else return
            }
            else -> return  // leave as Object
        }
        mv.visitTypeInsn(CHECKCAST, desc)
        when (type) {
            is KobolType.IntegerType  -> mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Long", "longValue", "()J", false)
            is KobolType.SmallIntType -> mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Integer", "intValue", "()I", false)
            is KobolType.BooleanType  -> mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Boolean", "booleanValue", "()Z", false)
            else -> {}
        }
    }

    /** Append the top-of-stack String to a StringBuilder below it. */
    internal fun appendString(mv: MethodVisitor) {
        mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
            "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false)
    }

    /** Convert TOS to String and append to StringBuilder below it. */
    internal fun appendValue(mv: MethodVisitor, type: KobolType) {
        boxAndToString(mv, type)
        appendString(mv)
    }

    internal fun boxAndToString(mv: MethodVisitor, type: KobolType) {
        when (type) {
            is KobolType.IntegerType -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Long", "toString", "(J)Ljava/lang/String;", false)
            is KobolType.SmallIntType -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "toString", "(I)Ljava/lang/String;", false)
            is KobolType.BooleanType -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Boolean", "toString", "(Z)Ljava/lang/String;", false)
            // F18: render DECIMAL/MONEY at its DECLARED scale (zero-pad up to it) instead of the
            // raw BigDecimal scale, so DECIMAL(18,8) holding 1.5 shows "1.50000000". Pad-only — a
            // value carrying more fraction digits is shown in full (never rounded → no hidden
            // precision, P4). Display-only; the stored value is untouched. Both DISPLAY and string
            // interpolation funnel through here, so one rule covers both (P1).
            is KobolType.DecimalType -> emitDisplayPadded(mv, type.scale)
            is KobolType.MoneyType   -> emitDisplayPadded(mv, type.scale)
            else -> mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Object", "toString", "()Ljava/lang/String;", false)
        }
    }

    /** Emit `KobolDecimal.toDisplayPadded(<BigDecimal on stack>, scale)` → String (F18). */
    private fun emitDisplayPadded(mv: MethodVisitor, scale: Int) {
        mv.visitLdcInsn(scale)
        mv.visitMethodInsn(INVOKESTATIC, KOBOL_DECIMAL, "toDisplayPadded",
            "(L$BIGDECIMAL;I)Ljava/lang/String;", false)
    }

    internal fun resolveSymbolType(ctx: MethodContext, name: String): KobolType {
        val local = ctx.getLocal(name)
        if (local != null) return local.type
        return when (val sym = checker.symbols.resolve(name)) {
            is Symbol.Variable        -> sym.type
            is Symbol.Constant        -> sym.type
            is Symbol.RecordSymbol    -> KobolType.RecordRefType(sym.name)
            is Symbol.VariantSymbol   -> KobolType.VariantRefType(sym.name)
            is Symbol.ProcedureSymbol -> sym.returnType ?: KobolType.VoidType
            is Symbol.NamedCondition  -> KobolType.BooleanType
            is Symbol.FlowSymbol      -> KobolType.JavaObjectType("org.kobol_lang.flow.FlowDefinition")
            null -> KobolType.UnknownType
        }
    }

    internal fun emitStartFlow(ctx: MethodContext, stmt: StartFlowStatement) {
        val field = flowFields[stmt.flowName.uppercase()]
            ?: error("Unknown flow '${stmt.flowName}' during code generation")
        emitExpr(ctx, stmt.runtime)
        if (stmt.giving != null) ctx.mv.visitInsn(DUP)
        ctx.mv.visitFieldInsn(
            GETSTATIC,
            ctx.owner,
            field,
            "Lorg/kobol_lang/flow/FlowDefinition;",
        )
        ctx.mv.visitMethodInsn(
            INVOKEINTERFACE,
            "org/kobol_lang/flow/FlowRuntime",
            "start",
            "(Lorg/kobol_lang/flow/FlowDefinition;)V",
            true,
        )
        stmt.giving?.let { emitStore(ctx, it) }
    }

    internal fun emitSendEvent(ctx: MethodContext, stmt: SendEventStatement) {
        emitExpr(ctx, stmt.target)
        emitExpr(ctx, stmt.event)
        ctx.mv.visitMethodInsn(
            INVOKEINTERFACE,
            "org/kobol_lang/flow/FlowRuntime",
            "send",
            "(Ljava/lang/String;)Z",
            true,
        )
        if (stmt.giving != null) emitStore(ctx, stmt.giving) else ctx.mv.visitInsn(POP)
    }

    internal fun emitStartJob(ctx: MethodContext, stmt: StartJobStatement) {
        val field = jobFields[stmt.procedureName.uppercase()]
            ?: error("Job procedure '${stmt.procedureName}' is not eligible for code generation")
        emitExpr(ctx, stmt.runtime)
        ctx.mv.visitFieldInsn(
            GETSTATIC,
            ctx.owner,
            field,
            "Lorg/kobol_lang/flow/JobDefinition;",
        )
        ctx.mv.visitMethodInsn(
            INVOKEINTERFACE,
            "org/kobol_lang/flow/JobRuntime",
            "submit",
            "(Lorg/kobol_lang/flow/JobDefinition;)V",
            true,
        )
    }

    internal fun emitScheduleJob(ctx: MethodContext, stmt: ScheduleJobStatement) {
        val field = jobFields[stmt.procedureName.uppercase()]
            ?: error("Job procedure '${stmt.procedureName}' is not eligible for code generation")
        emitExpr(ctx, stmt.runtime)
        ctx.mv.visitFieldInsn(
            GETSTATIC,
            ctx.owner,
            field,
            "Lorg/kobol_lang/flow/JobDefinition;",
        )
        emitExpr(ctx, stmt.schedule)
        ctx.mv.visitMethodInsn(
            INVOKEINTERFACE,
            "org/kobol_lang/flow/JobRuntime",
            "schedule",
            "(Lorg/kobol_lang/flow/JobDefinition;Ljava/lang/String;)V",
            true,
        )
    }

    private fun emitJobDefinition(
        mv: MethodVisitor,
        procedure: ProcedureDecl,
        fieldName: String,
        outerName: String,
    ) {
        val metafactory = Handle(
            H_INVOKESTATIC,
            "java/lang/invoke/LambdaMetafactory",
            "metafactory",
            "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;" +
                "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodType;" +
                "Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)" +
                "Ljava/lang/invoke/CallSite;",
            false,
        )
        mv.visitTypeInsn(NEW, "org/kobol_lang/flow/JobDefinition")
        mv.visitInsn(DUP)
        mv.visitLdcInsn(procedure.name)
        mv.visitInvokeDynamicInsn(
            "execute",
            "()Lorg/kobol_lang/flow/JobHandler;",
            metafactory,
            Type.getMethodType("(Lorg/kobol_lang/flow/JobContext;)V"),
            Handle(
                H_INVOKESTATIC,
                outerName,
                "__job_${javaIdent(procedure.name)}",
                "(Lorg/kobol_lang/flow/JobContext;)V",
                false,
            ),
            Type.getMethodType("(Lorg/kobol_lang/flow/JobContext;)V"),
        )
        mv.visitMethodInsn(
            INVOKESPECIAL,
            "org/kobol_lang/flow/JobDefinition",
            "<init>",
            "(Ljava/lang/String;Lorg/kobol_lang/flow/JobHandler;)V",
            false,
        )
        mv.visitFieldInsn(
            PUTSTATIC,
            outerName,
            fieldName,
            "Lorg/kobol_lang/flow/JobDefinition;",
        )
    }

    private fun emitWorkflowDefinition(
        mv: MethodVisitor,
        workflow: DurableWorkflowDecl,
        fieldName: String,
        outerName: String,
    ) {
        val index = fieldName.removePrefix("__WORKFLOW_").toInt()
        val metafactory = Handle(
            H_INVOKESTATIC,
            "java/lang/invoke/LambdaMetafactory",
            "metafactory",
            "(Ljava/lang/invoke/MethodHandles\$Lookup;Ljava/lang/String;" +
                "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodType;" +
                "Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)" +
                "Ljava/lang/invoke/CallSite;",
            false,
        )
        mv.visitTypeInsn(NEW, "org/kobol_lang/flow/WorkflowDefinition")
        mv.visitInsn(DUP)
        mv.visitLdcInsn(workflow.name)
        mv.visitLdcInsn(workflow.initialStep ?: "")
        mv.visitInvokeDynamicInsn(
            "execute",
            "()Lorg/kobol_lang/flow/WorkflowHandler;",
            metafactory,
            Type.getMethodType(
                "(Lorg/kobol_lang/flow/WorkflowContext;Ljava/lang/String;)" +
                    "Lorg/kobol_lang/flow/WorkflowDecision;",
            ),
            Handle(
                H_INVOKESTATIC,
                outerName,
                "__workflow_$index",
                "(Lorg/kobol_lang/flow/WorkflowContext;Ljava/lang/String;)" +
                    "Lorg/kobol_lang/flow/WorkflowDecision;",
                false,
            ),
            Type.getMethodType(
                "(Lorg/kobol_lang/flow/WorkflowContext;Ljava/lang/String;)" +
                    "Lorg/kobol_lang/flow/WorkflowDecision;",
            ),
        )
        mv.visitMethodInsn(
            INVOKESPECIAL,
            "org/kobol_lang/flow/WorkflowDefinition",
            "<init>",
            "(Ljava/lang/String;Ljava/lang/String;Lorg/kobol_lang/flow/WorkflowHandler;)V",
            false,
        )
        mv.visitFieldInsn(
            PUTSTATIC,
            outerName,
            fieldName,
            "Lorg/kobol_lang/flow/WorkflowDefinition;",
        )
    }

    private fun emitWorkflowHandler(
        cw: ClassWriter,
        workflow: DurableWorkflowDecl,
        index: Int,
        owner: String,
    ) {
        workflowInputNames = workflow.inputs.map { it.name }.toSet()
        val contextType = TypeSpec.NamedType(
            "org.kobol_lang.flow.WorkflowContext",
            workflow.pos,
        )
        val textType = TypeSpec.TextType(null, pos = workflow.pos)
        val synthetic = ProcedureDecl(
            "__workflow_$index",
            listOf(
                ProcParam("CONTEXT", contextType, workflow.pos),
                ProcParam("STEP", textType, workflow.pos),
            ),
            null,
            emptyList(),
            workflow.pos,
        )
        val mv = cw.visitMethod(
            ACC_PRIVATE or ACC_STATIC or ACC_SYNTHETIC,
            "__workflow_$index",
            "(Lorg/kobol_lang/flow/WorkflowContext;Ljava/lang/String;)" +
                "Lorg/kobol_lang/flow/WorkflowDecision;",
            null,
            arrayOf("java/lang/Exception"),
        )
        val ctx = MethodContext(mv, owner, synthetic)
        mv.visitCode()
        for (step in workflow.steps) {
            val next = Label()
            mv.visitVarInsn(ALOAD, 1)
            mv.visitLdcInsn(step.name)
            mv.visitMethodInsn(
                INVOKEVIRTUAL,
                "java/lang/String",
                "equals",
                "(Ljava/lang/Object;)Z",
                false,
            )
            mv.visitJumpInsn(IFEQ, next)
            step.body.forEach { emitStatement(ctx, it) }
            mv.visitLabel(next)
        }
        mv.visitTypeInsn(NEW, "java/lang/IllegalStateException")
        mv.visitInsn(DUP)
        mv.visitTypeInsn(NEW, "java/lang/StringBuilder")
        mv.visitInsn(DUP)
        mv.visitLdcInsn("Unknown step '")
        mv.visitMethodInsn(
            INVOKESPECIAL,
            "java/lang/StringBuilder",
            "<init>",
            "(Ljava/lang/String;)V",
            false,
        )
        mv.visitVarInsn(ALOAD, 1)
        mv.visitMethodInsn(
            INVOKEVIRTUAL,
            "java/lang/StringBuilder",
            "append",
            "(Ljava/lang/String;)Ljava/lang/StringBuilder;",
            false,
        )
        mv.visitLdcInsn("' in durable workflow '${workflow.name}'")
        mv.visitMethodInsn(
            INVOKEVIRTUAL,
            "java/lang/StringBuilder",
            "append",
            "(Ljava/lang/String;)Ljava/lang/StringBuilder;",
            false,
        )
        mv.visitMethodInsn(
            INVOKEVIRTUAL,
            "java/lang/StringBuilder",
            "toString",
            "()Ljava/lang/String;",
            false,
        )
        mv.visitMethodInsn(
            INVOKESPECIAL,
            "java/lang/IllegalStateException",
            "<init>",
            "(Ljava/lang/String;)V",
            false,
        )
        mv.visitInsn(ATHROW)
        mv.visitMaxs(0, 0)
        mv.visitEnd()
        workflowInputNames = emptySet()
    }

    private fun emitJobBridge(cw: ClassWriter, procedure: ProcedureDecl, owner: String) {
        val mv = cw.visitMethod(
            ACC_PRIVATE or ACC_STATIC or ACC_SYNTHETIC,
            "__job_${javaIdent(procedure.name)}",
            "(Lorg/kobol_lang/flow/JobContext;)V",
            null,
            null,
        )
        mv.visitCode()
        mv.visitMethodInsn(INVOKESTATIC, owner, javaIdent(procedure.name), "()V", false)
        mv.visitInsn(RETURN)
        mv.visitMaxs(0, 0)
        mv.visitEnd()
    }

    internal fun inferExprType(expr: Expression): KobolType {
        val t = checker.typeOf(expr)
        if (t != KobolType.UnknownType) return t
        return when (expr) {
            is Literal -> when (expr.kind) {
                LiteralKind.INTEGER -> KobolType.IntegerType
                LiteralKind.DECIMAL -> KobolType.DecimalType(10, 2)
                LiteralKind.STRING  -> KobolType.TextType(null)
                LiteralKind.BOOLEAN -> KobolType.BooleanType
            }
            is StringTemplateExpr -> KobolType.TextType(null)
            // `__self.field` inside a synthesised record CONDITION method: resolve the
            // field type from the record symbol (the checker never saw these nodes).
            is Reference -> {
                val rec = conditionSelfRecord
                if (rec != null && expr.parts.firstOrNull() == "__self" && expr.parts.size >= 2) {
                    val recSym = checker.symbols.resolve(rec) as? Symbol.RecordSymbol
                    val field  = expr.parts[1]
                    when {
                        recSym == null -> KobolType.UnknownType
                        recSym.conditions.containsKey(field) -> KobolType.BooleanType
                        else -> recSym.fields[field] ?: KobolType.UnknownType
                    }
                } else KobolType.UnknownType
            }
            else -> KobolType.UnknownType
        }
    }

    // -------------------------------------------------------------------------
    // Name helpers (mirrored from JavaTranspiler)
    // Cache results — both functions are pure and the same identifier can appear
    // dozens of times during codegen (field accesses, method calls, type descriptors).
    // -------------------------------------------------------------------------

    private val javaClassCache = HashMap<String, String>()
    private val javaIdentCache = HashMap<String, String>()

    fun javaClass(kobolName: String): String =
        javaClassCache.getOrPut(kobolName) {
            kobolName.split("-").joinToString("") { part ->
                part.lowercase().replaceFirstChar { c -> c.uppercase() }
            }
        }

    fun javaIdent(kobolName: String): String =
        javaIdentCache.getOrPut(kobolName) {
            val parts = kobolName.lowercase().split("-")
            parts[0] + parts.drop(1).joinToString("") { it.replaceFirstChar { c -> c.uppercase() } }
        }

    /** Synthetic method name for a record CONDITION predicate. `$`-prefixed to never collide with a field name. */
    internal fun condMethodName(conditionName: String): String = "cond\$${javaIdent(conditionName)}"

    // -------------------------------------------------------------------------
    // LOG statement
    // -------------------------------------------------------------------------

    inner class MethodContext(
        val mv: MethodVisitor,
        val owner: String,
        val proc: ProcedureDecl,
    ) {
        private val locals = LinkedHashMap<String, LocalVar>()
        // nextSlot tracks the next free JVM local variable slot.
        // INTEGER (long) occupies 2 slots; all other types occupy 1.
        private var nextSlot: Int = proc.params.sumOf { p ->
            if (checker.toKobolType(p.type) is KobolType.IntegerType) 2 else 1
        }

        init {
            var s = 0
            for (p in proc.params) {
                val kt = checker.toKobolType(p.type)
                locals[p.name] = LocalVar(p.name, kt, s)
                s += if (kt is KobolType.IntegerType) 2 else 1
            }
        }

        fun defineLocal(name: String, type: KobolType, slot: Int) {
            locals[name] = LocalVar(name, type, slot)
            // Ensure nextSlot is always past the highest defined slot
            val slotEnd = slot + if (type is KobolType.IntegerType) 2 else 1
            if (slotEnd > nextSlot) nextSlot = slotEnd
        }

        fun allocLocal(name: String, type: KobolType): Int {
            val slot = nextSlot
            locals[name] = LocalVar(name, type, slot)
            nextSlot += if (type is KobolType.IntegerType) 2 else 1
            return slot
        }

        fun getLocal(name: String): LocalVar? = locals[name]
        fun localValues(): List<LocalVar> = locals.values.toList()
    }
}
