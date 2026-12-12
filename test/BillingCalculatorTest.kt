package io.github.hemimogph

import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class BillingCalculatorTest {
    private val day = RatePeriod(120, 1080, 100, -1)
    private val night = RatePeriod(1080, 1560, 200, -1)

    @Test
    fun `parses normal and extended times`() {
        assertEquals(120, parseRateTime("0200", 1440, "start"))
        assertEquals(1440, parseRateTime("2400", 1440, "start"))
        assertEquals(1560, parseRateTime("2600", 2880, "end"))
        assertEquals(2880, parseRateTime("4800", 2880, "end"))
        assertEquals("0200", formatRateTime(120))
        assertEquals("2600", formatRateTime(1560))

        assertFailsWith<RateValidationException> { parseRateTime("1860", 1440, "start") }
        assertFailsWith<RateValidationException> { parseRateTime("2500", 1440, "start") }
    }

    @Test
    fun `validates circular complete coverage`() {
        assertEquals(listOf(day, night), validateRatePeriods(listOf(night, day)))
        validateRatePeriods(listOf(RatePeriod(0, 1440, 100, -1)))
        validateRatePeriods(listOf(RatePeriod(1440, 2880, 100, 7900)))

        assertFailsWith<RateValidationException> {
            validateRatePeriods(listOf(RatePeriod(120, 1080, 100, -1)))
        }
        assertFailsWith<RateValidationException> {
            validateRatePeriods(
                listOf(
                    RatePeriod(0, 800, 100, -1),
                    RatePeriod(700, 1440, 100, -1),
                ),
            )
        }
        assertFailsWith<RateValidationException> {
            validateRatePeriods(listOf(RatePeriod(1080, 120, 100, -1)))
        }
    }

    @Test
    fun `does not split a cross-midnight period at midnight`() {
        val entered = utcMillis(2026, 1, 1, 23, 50)
        val calculated = utcMillis(2026, 1, 2, 0, 10)

        assertEquals(200, calculateBill(entered, calculated, listOf(day, night), ZoneOffset.UTC))
    }

    @Test
    fun `changes rate at the first entry-aligned half hour after a period boundary`() {
        val entered = utcMillis(2026, 1, 1, 17, 50)
        val calculated = utcMillis(2026, 1, 1, 18, 21)

        assertEquals(
            100,
            calculateBill(
                entered,
                utcMillis(2026, 1, 1, 18, 10),
                listOf(day, night),
                ZoneOffset.UTC,
            ),
        )
        assertEquals(100, calculateBill(entered, calculated, listOf(day, night), ZoneOffset.UTC))

        assertEquals(
            BillCalculation(
                periodCharges = listOf(
                    PeriodCharge(entered, utcMillis(2026, 1, 1, 18, 20), 100),
                    PeriodCharge(utcMillis(2026, 1, 1, 18, 20), calculated, 0),
                ),
                totalAmount = 100,
            ),
            calculateBillBreakdown(entered, calculated, listOf(day, night), ZoneOffset.UTC),
        )
    }

    @Test
    fun `keeps a crossed boundary in the current half-hour charge`() {
        val morning = RatePeriod(600, 1080, 100, -1)
        val overnight = RatePeriod(1080, 2040, 200, -1)
        val entered = utcMillis(2026, 1, 1, 9, 45)
        val calculated = utcMillis(2026, 1, 1, 10, 31)

        assertEquals(
            BillCalculation(
                periodCharges = listOf(
                    PeriodCharge(entered, utcMillis(2026, 1, 1, 10, 15), 200),
                    PeriodCharge(utcMillis(2026, 1, 1, 10, 15), calculated, 100),
                ),
                totalAmount = 300,
            ),
            calculateBillBreakdown(entered, calculated, listOf(morning, overnight), ZoneOffset.UTC),
        )
    }

    @Test
    fun `applies amount cap per period occurrence`() {
        val cappedNight = night.copy(amountPerHalfHour = 1500, maxAmount = 7900)
        val entered = utcMillis(2026, 1, 1, 18, 0)
        val calculated = utcMillis(2026, 1, 2, 2, 0)

        assertEquals(7900, calculateBill(entered, calculated, listOf(day, cappedNight), ZoneOffset.UTC))
    }

    @Test
    fun `applies the daily cap across rate periods and midnight`() {
        val entered = utcMillis(2026, 1, 1, 17, 50)
        val calculated = utcMillis(2026, 1, 2, 2, 30)
        val periods = listOf(day, night.copy(maxAmount = 400))

        val capped = calculateBillBreakdown(entered, calculated, periods, ZoneOffset.UTC, dailyMaxAmount = 600)
        assertEquals(
            BillCalculation(listOf(PeriodCharge(entered, calculated, 600, dailyCapApplied = true)), 600),
            capped,
        )

        val uncapped = calculateBillBreakdown(entered, calculated, periods, ZoneOffset.UTC, dailyMaxAmount = 601)
        assertEquals(listOf(100L, 400L, 100L), uncapped.periodCharges.map(PeriodCharge::amount))
        assertEquals(600, uncapped.totalAmount)
    }

    @Test
    fun `starts a new daily cap exactly 24 hours after entry`() {
        val entered = utcMillis(2026, 1, 1, 23, 50)
        val nextWindow = utcMillis(2026, 1, 2, 23, 50)
        val calculated = utcMillis(2026, 1, 3, 0, 26)
        val periods = listOf(day, night)

        assertEquals(
            BillCalculation(
                listOf(
                    PeriodCharge(entered, nextWindow, 500, dailyCapApplied = true),
                    PeriodCharge(nextWindow, calculated, 400),
                ),
                900,
            ),
            calculateBillBreakdown(entered, calculated, periods, ZoneOffset.UTC, dailyMaxAmount = 500),
        )
        val nextCapped = utcMillis(2026, 1, 3, 0, 56)
        assertEquals(
            BillCalculation(
                listOf(
                    PeriodCharge(entered, nextWindow, 500, dailyCapApplied = true),
                    PeriodCharge(nextWindow, nextCapped, 500, dailyCapApplied = true),
                ),
                1000,
            ),
            calculateBillBreakdown(entered, nextCapped, periods, ZoneOffset.UTC, dailyMaxAmount = 500),
        )
        val nextFree = utcMillis(2026, 1, 2, 23, 55)
        assertEquals(500, calculateBill(entered, nextFree, periods, ZoneOffset.UTC, dailyMaxAmount = 500))
    }

    @Test
    fun `applies a period cap once when its occurrence spans two daily windows`() {
        val entered = utcMillis(2026, 1, 1, 10, 0)
        val calculated = utcMillis(2026, 1, 2, 12, 0)
        val periods = listOf(RatePeriod(0, 1440, 100, 400))

        assertEquals(800, calculateBill(entered, calculated, periods, ZoneOffset.UTC, dailyMaxAmount = 900))
        assertEquals(800, calculateBill(entered, calculated, periods, ZoneOffset.UTC, dailyMaxAmount = -1))
    }

    @Test
    fun `waives a final partial unit through five minutes`() {
        val fullDay = listOf(RatePeriod(0, 1440, 100, -1))
        val entered = utcMillis(2026, 1, 1, 10, 0)

        assertEquals(100, calculateBill(entered, entered + 30 * 60 * 1000, fullDay, ZoneOffset.UTC))
        assertEquals(100, calculateBill(entered, entered + 30 * 60 * 1000 + 1, fullDay, ZoneOffset.UTC))
        assertEquals(100, calculateBill(entered, entered + 35 * 60 * 1000, fullDay, ZoneOffset.UTC))
        assertEquals(200, calculateBill(entered, entered + 35 * 60 * 1000 + 1, fullDay, ZoneOffset.UTC))
    }

    @Test
    fun `waives a short final unit after multiple full units in one rate period`() {
        val fullDay = listOf(RatePeriod(0, 1440, 750, -1))
        val entered = utcMillis(2026, 9, 21, 10, 7)
        val calculated = utcMillis(2026, 9, 21, 11, 39)

        assertEquals(
            BillCalculation(
                periodCharges = listOf(PeriodCharge(entered, calculated, 2250)),
                totalAmount = 2250,
            ),
            calculateBillBreakdown(entered, calculated, fullDay, ZoneOffset.UTC),
        )
    }

    @Test
    fun `does not charge a final period shorter than five minutes`() {
        val fullDay = listOf(RatePeriod(0, 1440, 100, -1))
        val entered = utcMillis(2026, 1, 1, 10, 0)
        val calculated = entered + 5 * 60 * 1000 - 1

        assertEquals(
            BillCalculation(
                periodCharges = listOf(PeriodCharge(entered, calculated, 0)),
                totalAmount = 0,
            ),
            calculateBillBreakdown(entered, calculated, fullDay, ZoneOffset.UTC),
        )
    }

    @Test
    fun `does not charge a final period lasting exactly five minutes`() {
        val fullDay = listOf(RatePeriod(0, 1440, 100, -1))
        val entered = utcMillis(2026, 1, 1, 10, 0)
        val calculated = entered + 5L * 60L * 1000L

        assertEquals(
            BillCalculation(
                periodCharges = listOf(PeriodCharge(entered, calculated, 0)),
                totalAmount = 0,
            ),
            calculateBillBreakdown(entered, calculated, fullDay, ZoneOffset.UTC),
        )
    }

    private fun utcMillis(
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int,
    ): Long = LocalDateTime.of(year, month, day, hour, minute).toInstant(ZoneOffset.UTC).toEpochMilli()
}
