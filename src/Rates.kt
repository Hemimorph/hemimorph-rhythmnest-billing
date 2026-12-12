package io.github.hemimogph

import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.upsert

data class Debt(
    val userId: String,
    val balance: Long,
)

data class RateConfiguration(
    val periods: List<RatePeriod>,
    val dailyMaxAmount: Long,
)

suspend fun DatabaseQueue.rates(): RateConfiguration = execute("rates") {
    loadRateConfiguration()
}

suspend fun DatabaseQueue.replaceRates(
    periods: List<RatePeriod>?,
    operatorId: String,
    note: String,
    requestedAtMs: Long,
    dailyMaxAmount: Long? = null,
): MutationResult {
    if (periods == null && dailyMaxAmount == null) {
        throw RateValidationException("At least one of periods or dailyMaxAmount is required")
    }
    val validatedPeriods = periods?.let(::validateRatePeriods)
    dailyMaxAmount?.let(::validateDailyMaxAmount)
    return write(
        "replaceRates",
        mapOf(
            "periods" to validatedPeriods,
            "dailyMaxAmount" to dailyMaxAmount,
            "operatorId" to operatorId,
            "note" to note,
            "requestedAtMs" to requestedAtMs,
        ),
    ) {
        if (!isAdministrator(operatorId)) {
            insertOperation(
                requestedAtMs,
                operatorId,
                "rates",
                OperationType.RATE_UPDATE,
                false,
                deniedNote("NOT_ADMIN", note),
            )
            return@write MutationResult.DENIED_PERMISSION
        }
        val current = loadRateConfiguration()
        val updated = RateConfiguration(
            periods = validatedPeriods ?: current.periods,
            dailyMaxAmount = dailyMaxAmount ?: current.dailyMaxAmount,
        )
        if (current == updated) return@write MutationResult.NO_CHANGE

        if (current.periods != updated.periods) {
            Rates.deleteAll()
            updated.periods.forEach { period ->
                Rates.insert {
                    it[startMinute] = period.startMinute
                    it[endMinute] = period.endMinute
                    it[amountPerHalfHour] = period.amountPerHalfHour
                    it[maxAmount] = period.maxAmount
                }
            }
        }
        if (current.dailyMaxAmount != updated.dailyMaxAmount) {
            RateSettings.upsert(RateSettings.id) {
                it[id] = SINGLETON_ID
                it[RateSettings.dailyMaxAmount] = updated.dailyMaxAmount
            }
        }
        insertOperation(
            requestedAtMs,
            operatorId,
            "rates",
            OperationType.RATE_UPDATE,
            true,
            note,
        )
        MutationResult.APPLIED
    }
}

suspend fun DatabaseQueue.debts(
    operatorId: String,
    requestedAtMs: Long,
): AccessResult<List<Debt>> = write(
    "debts",
    mapOf("operatorId" to operatorId, "requestedAtMs" to requestedAtMs),
) {
    if (!isAdministrator(operatorId)) {
        insertOperation(
            requestedAtMs,
            operatorId,
            "debts",
            OperationType.DEBTS_QUERY,
            false,
            "NOT_ADMIN",
        )
        return@write AccessResult(false, null)
    }
    val debts = Balances.selectAll()
        .where { Balances.amountMinor less 0L }
        .orderBy(
            Balances.amountMinor to SortOrder.ASC,
            Balances.userId to SortOrder.ASC,
        )
        .map { Debt(it[Balances.userId], it[Balances.amountMinor]) }
    AccessResult(true, debts)
}

internal fun JdbcTransaction.loadRateConfiguration(): RateConfiguration {
    val periods = Rates.selectAll()
        .orderBy(Rates.startMinute to SortOrder.ASC)
        .map {
            RatePeriod(
                startMinute = it[Rates.startMinute],
                endMinute = it[Rates.endMinute],
                amountPerHalfHour = it[Rates.amountPerHalfHour],
                maxAmount = it[Rates.maxAmount],
            )
        }
    val dailyMaxAmount = RateSettings.selectAll().singleOrNull()?.get(RateSettings.dailyMaxAmount) ?: -1L
    return RateConfiguration(
        if (periods.isEmpty()) emptyList() else validateRatePeriods(periods),
        dailyMaxAmount,
    )
}

internal fun deniedNote(reason: String, note: String): String =
    if (note.isBlank()) reason else "$reason: $note"
