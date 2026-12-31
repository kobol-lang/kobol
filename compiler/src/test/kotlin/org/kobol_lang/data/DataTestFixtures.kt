package org.kobol_lang.data

import java.util.Optional

interface AggregateStore<T, I> {
    fun find(id: I): Optional<T>
    fun save(aggregate: T): T
    fun delete(id: I, expectedVersion: Long)
}

class TestAggregateStore : AggregateStore<Any, Any> {
    companion object {
        @JvmField var stored: Any? = null
        @JvmField var deletedId: Any? = null
        @JvmField var deletedVersion: Long = -1
    }

    override fun find(id: Any): Optional<Any> = Optional.ofNullable(stored)

    override fun save(aggregate: Any): Any {
        stored = aggregate
        return aggregate
    }

    override fun delete(id: Any, expectedVersion: Long) {
        deletedId = id
        deletedVersion = expectedVersion
    }
}

class TransactionOptions {
    companion object {
        @JvmStatic
        fun defaults() = TransactionOptions()
    }
}

fun interface TransactionWork<T> {
    @Throws(Exception::class)
    fun execute(unitOfWork: UnitOfWork): T
}

interface TransactionRuntime {
    fun <T> execute(options: TransactionOptions, work: TransactionWork<T>): T
}

fun interface UnitOfWork {
    fun touch()

    fun fail() {
        throw IllegalStateException("transaction failed")
    }
}

class TestTransactionRuntime : TransactionRuntime {
    companion object {
        @JvmField var began = 0
        @JvmField var committed = 0
        @JvmField var rolledBack = 0
        @JvmField var touches = 0
    }

    init {
        began = 0
        committed = 0
        rolledBack = 0
        touches = 0
    }

    override fun <T> execute(
        options: TransactionOptions,
        work: TransactionWork<T>,
    ): T {
        began++
        val unit = UnitOfWork { touches++ }
        return try {
            val result = work.execute(unit)
            committed++
            result
        } catch (failure: Throwable) {
            rolledBack++
            throw failure
        }
    }
}
