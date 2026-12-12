package io.github.hemimogph

import io.ktor.client.statement.bodyAsText
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ApiRoutingTest {
    private val routes = listOf(
        HttpMethod.Get to "/guest/user/profile",
        HttpMethod.Put to "/guest/user/profile",
        HttpMethod.Put to "/guest/user/login",
        HttpMethod.Put to "/guest/user/logout",
        HttpMethod.Get to "/guest/count",
        HttpMethod.Get to "/guest/user/bill",
        HttpMethod.Get to "/guest/user/balance",
        HttpMethod.Get to "/guest/user/changes",
        HttpMethod.Get to "/admin/user",
        HttpMethod.Put to "/admin/user",
        HttpMethod.Delete to "/admin/user",
        HttpMethod.Post to "/admin/user/balance",
        HttpMethod.Put to "/admin/rates",
        HttpMethod.Get to "/admin/debts",
    )

    @Test
    fun `all API routes require authentication`() = testApplication {
        application { testRootModule("test-token") }

        routes.forEach { (method, path) ->
            assertEquals(
                HttpStatusCode.Unauthorized,
                client.request(path) { this.method = method }.status,
                "$method $path",
            )
        }
    }

    @Test
    fun `rejects an incorrect API token`() = testApplication {
        application { testRootModule("test-token") }

        val response = client.request("/guest/count") {
            method = HttpMethod.Get
            bearerAuth("wrong-token")
        }

        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun `returns whether a user is an administrator`() = testApplication {
        val queue = createTestDatabaseQueue()
        application { rootModule(queue, "test-token") }

        try {
            val administrator = client.request("/admin/admin") {
                method = HttpMethod.Get
                bearerAuth("test-token")
            }
            val regularUser = client.request("/admin/guest") {
                method = HttpMethod.Get
                bearerAuth("test-token")
            }

            assertEquals(HttpStatusCode.OK, administrator.status)
            assertEquals(
                """{"userId":"admin","isAdministrator":true}""",
                administrator.bodyAsText(),
            )
            assertEquals(HttpStatusCode.OK, regularUser.status)
            assertEquals(
                """{"userId":"guest","isAdministrator":false}""",
                regularUser.bodyAsText(),
            )
        } finally {
            queue.shutdown()
        }
    }

    @Test
    fun `rejects invalid change limit`() = testApplication {
        application { testRootModule("test-token") }

        val response = client.request("/guest/user/changes?limit=0") {
            method = HttpMethod.Get
            bearerAuth("test-token")
        }

        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `rejects zero balance adjustment`() = testApplication {
        application { testRootModule("test-token") }

        val response = client.request("/admin/user/balance") {
            method = HttpMethod.Post
            bearerAuth("test-token")
            header("X-Operator-Id", "admin")
            header("X-Request-Timestamp", System.currentTimeMillis())
            contentType(ContentType.Application.Json)
            setBody("""{"delta":0,"reason":"test"}""")
        }

        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `rejects blank balance adjustment reason`() = testApplication {
        application { testRootModule("test-token") }

        val response = client.request("/admin/user/balance") {
            method = HttpMethod.Post
            bearerAuth("test-token")
            header("X-Operator-Id", "admin")
            header("X-Request-Timestamp", System.currentTimeMillis())
            contentType(ContentType.Application.Json)
            setBody("""{"delta":100,"reason":" "}""")
        }

        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `requires operator header`() = testApplication {
        application { testRootModule("test-token") }

        val response = client.request("/guest/user/balance") {
            method = HttpMethod.Get
            bearerAuth("test-token")
            header("X-Request-Timestamp", System.currentTimeMillis())
        }

        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `requires a current request timestamp`() = testApplication {
        application { testRootModule("test-token") }

        val missing = client.request("/guest/user/balance") {
            method = HttpMethod.Get
            bearerAuth("test-token")
            header("X-Operator-Id", "user")
        }
        val stale = client.request("/guest/user/balance") {
            method = HttpMethod.Get
            bearerAuth("test-token")
            header("X-Operator-Id", "user")
            header("X-Request-Timestamp", System.currentTimeMillis() - 60_001)
        }

        assertEquals(HttpStatusCode.BadRequest, missing.status)
        assertEquals(HttpStatusCode.BadRequest, stale.status)
    }

    @Test
    fun `rejects unauthorized guest delegation`() = testApplication {
        val queue = createTestDatabaseQueue()
        application { rootModule(queue, "test-token") }

        try {
            val response = client.request("/guest/guest/login") {
                method = HttpMethod.Put
                bearerAuth("test-token")
                header("X-Operator-Id", "outsider")
                header("X-Request-Timestamp", System.currentTimeMillis())
                contentType(ContentType.Application.Json)
                setBody("""{"note":"attempt"}""")
            }

            assertEquals(HttpStatusCode.Forbidden, response.status)
            assertEquals(0, queue.guestCount())
        } finally {
            queue.shutdown()
        }
    }

    @Test
    fun `profile route stores updates preserves and clears contact`() = testApplication {
        val queue = createTestDatabaseQueue()
        application { rootModule(queue, "test-token") }

        try {
            val requestedAtMs = System.currentTimeMillis()
            val missing = client.request("/guest/missing/profile") {
                method = HttpMethod.Get
                bearerAuth("test-token")
                header("X-Operator-Id", "missing")
                header("X-Request-Timestamp", requestedAtMs)
            }
            assertEquals(HttpStatusCode.NoContent, missing.status)

            val created = client.request("/guest/guest/profile") {
                method = HttpMethod.Put
                bearerAuth("test-token")
                header("X-Operator-Id", "guest")
                header("X-Request-Timestamp", requestedAtMs + 1)
                contentType(ContentType.Application.Json)
                setBody("""{"contact":" 13800138000 "}""")
            }
            assertEquals(HttpStatusCode.NoContent, created.status)
            assertEquals("13800138000", queue.storedContact("guest"))

            val fetched = client.request("/guest/guest/profile") {
                method = HttpMethod.Get
                bearerAuth("test-token")
                header("X-Operator-Id", "guest")
                header("X-Request-Timestamp", requestedAtMs + 2)
            }
            assertEquals(HttpStatusCode.OK, fetched.status)
            assertEquals("""{"contact":"13800138000"}""", fetched.bodyAsText())

            val omitted = client.request("/guest/guest/profile") {
                method = HttpMethod.Put
                bearerAuth("test-token")
                header("X-Operator-Id", "guest")
                header("X-Request-Timestamp", requestedAtMs + 3)
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            assertEquals(HttpStatusCode.NoContent, omitted.status)
            assertEquals("13800138000", queue.storedContact("guest"))

            val explicitNull = client.request("/guest/guest/profile") {
                method = HttpMethod.Put
                bearerAuth("test-token")
                header("X-Operator-Id", "guest")
                header("X-Request-Timestamp", requestedAtMs + 4)
                contentType(ContentType.Application.Json)
                setBody("""{"contact":null}""")
            }
            assertEquals(HttpStatusCode.NoContent, explicitNull.status)
            assertEquals("13800138000", queue.storedContact("guest"))

            val denied = client.request("/guest/guest/profile") {
                method = HttpMethod.Put
                bearerAuth("test-token")
                header("X-Operator-Id", "outsider")
                header("X-Request-Timestamp", requestedAtMs + 5)
                contentType(ContentType.Application.Json)
                setBody("""{"contact":"should-not-be-stored"}""")
            }
            assertEquals(HttpStatusCode.Forbidden, denied.status)
            assertEquals("13800138000", queue.storedContact("guest"))

            val deniedRead = client.request("/guest/guest/profile") {
                method = HttpMethod.Get
                bearerAuth("test-token")
                header("X-Operator-Id", "outsider")
                header("X-Request-Timestamp", requestedAtMs + 6)
            }
            assertEquals(HttpStatusCode.Forbidden, deniedRead.status)

            val cleared = client.request("/guest/guest/profile") {
                method = HttpMethod.Put
                bearerAuth("test-token")
                header("X-Operator-Id", "admin")
                header("X-Request-Timestamp", requestedAtMs + 7)
                contentType(ContentType.Application.Json)
                setBody("""{"contact":"   "}""")
            }
            assertEquals(HttpStatusCode.NoContent, cleared.status)
            assertEquals(null, queue.storedContact("guest"))

            val empty = client.request("/guest/guest/profile") {
                method = HttpMethod.Get
                bearerAuth("test-token")
                header("X-Operator-Id", "admin")
                header("X-Request-Timestamp", requestedAtMs + 8)
            }
            assertEquals(HttpStatusCode.NoContent, empty.status)
        } finally {
            queue.shutdown()
        }
    }

    @Test
    fun `parses supported change limits`() {
        assertEquals(5, parseChangesLimit(null))
        assertEquals(1, parseChangesLimit("1"))
        assertEquals(-1, parseChangesLimit("-1"))
        assertFailsWith<ApiValidationException> { parseChangesLimit("invalid") }
        assertFailsWith<ApiValidationException> { parseChangesLimit("-2") }
    }

    @Test
    fun `routes execute database operations`() = testApplication {
        val queue = createTestDatabaseQueue()
        application { rootModule(queue, "test-token") }

        try {
            val enteredAtMs = System.currentTimeMillis()
            val login = client.request("/guest/guest/login") {
                method = HttpMethod.Put
                bearerAuth("test-token")
                header("X-Operator-Id", "guest")
                header("X-Request-Timestamp", enteredAtMs)
                contentType(ContentType.Application.Json)
                setBody("""{"note":"enter"}""")
            }
            assertEquals(HttpStatusCode.NoContent, login.status)

            val count = client.request("/guest/count") {
                method = HttpMethod.Get
                bearerAuth("test-token")
            }
            assertEquals(HttpStatusCode.OK, count.status)
            assertEquals(
                """{"count":1,"guests":[{"userId":"guest","enteredAtMs":$enteredAtMs}]}""",
                count.bodyAsText(),
            )

            val adjustment = client.request("/admin/guest/balance") {
                method = HttpMethod.Post
                bearerAuth("test-token")
                header("X-Operator-Id", "admin")
                header("X-Request-Timestamp", System.currentTimeMillis())
                contentType(ContentType.Application.Json)
                setBody("""{"delta":-500,"reason":"charge"}""")
            }
            assertEquals(HttpStatusCode.Created, adjustment.status)

            val balance = client.request("/guest/guest/balance") {
                method = HttpMethod.Get
                bearerAuth("test-token")
                header("X-Operator-Id", "guest")
                header("X-Request-Timestamp", System.currentTimeMillis())
            }
            assertEquals(HttpStatusCode.OK, balance.status)
            assertEquals("""{"userId":"guest","balance":-500}""", balance.bodyAsText())

            val changes = client.request("/guest/guest/changes") {
                method = HttpMethod.Get
                bearerAuth("test-token")
                header("X-Operator-Id", "guest")
                header("X-Request-Timestamp", System.currentTimeMillis())
            }
            assertEquals(HttpStatusCode.OK, changes.status)
            assertTrue(changes.bodyAsText().contains("\"reason\":\"charge\""))
            assertTrue(changes.bodyAsText().contains("\"type\":\"ADMIN_ADJUST\""))

            val bill = client.request("/guest/guest/bill") {
                method = HttpMethod.Get
                bearerAuth("test-token")
                header("X-Operator-Id", "guest")
                header("X-Request-Timestamp", System.currentTimeMillis())
            }
            assertEquals(HttpStatusCode.OK, bill.status)
            assertTrue(bill.bodyAsText().contains("\"enteredAtMs\":$enteredAtMs"))
            assertTrue(bill.bodyAsText().contains("\"periodCharges\":"))

            val exitedAtMs = enteredAtMs + 1_000
            val logout = client.request("/guest/guest/logout") {
                method = HttpMethod.Put
                bearerAuth("test-token")
                header("X-Operator-Id", "guest")
                header("X-Request-Timestamp", exitedAtMs)
                contentType(ContentType.Application.Json)
                setBody("""{"note":"leave"}""")
            }
            assertEquals(HttpStatusCode.OK, logout.status)
            assertEquals(
                """{"userId":"guest","enteredAtMs":$enteredAtMs,"exitedAtMs":$exitedAtMs,"periodCharges":[{"startedAtMs":$enteredAtMs,"endedAtMs":$exitedAtMs,"amount":0}],"totalAmount":0,"remainingBalance":-500}""",
                logout.bodyAsText(),
            )

            val duplicateLogout = client.request("/guest/guest/logout") {
                method = HttpMethod.Put
                bearerAuth("test-token")
                header("X-Operator-Id", "guest")
                header("X-Request-Timestamp", exitedAtMs + 1)
                contentType(ContentType.Application.Json)
                setBody("""{"note":"duplicate"}""")
            }
            assertEquals(HttpStatusCode.Conflict, duplicateLogout.status)

            val inactiveBill = client.request("/guest/guest/bill") {
                method = HttpMethod.Get
                bearerAuth("test-token")
                header("X-Operator-Id", "guest")
                header("X-Request-Timestamp", exitedAtMs + 2)
            }
            assertEquals(HttpStatusCode.NoContent, inactiveBill.status)
        } finally {
            queue.shutdown()
        }
    }

    @Test
    fun `rates are public but updates require an administrator`() = testApplication {
        val queue = createTestDatabaseQueue()
        application { rootModule(queue, "test-token") }

        try {
            val publicRates = client.request("/admin/rates") { method = HttpMethod.Get }
            assertEquals(HttpStatusCode.OK, publicRates.status)

            val denied = client.request("/admin/rates") {
                method = HttpMethod.Put
                bearerAuth("test-token")
                header("X-Operator-Id", "outsider")
                header("X-Request-Timestamp", System.currentTimeMillis())
                contentType(ContentType.Application.Json)
                setBody(
                    """{"periods":[{"start":"0000","end":"2400","amountPerHalfHour":100,"maxAmount":7900}]}""",
                )
            }
            assertEquals(HttpStatusCode.Forbidden, denied.status)

            val updated = client.request("/admin/rates") {
                method = HttpMethod.Put
                bearerAuth("test-token")
                header("X-Operator-Id", "admin")
                header("X-Request-Timestamp", System.currentTimeMillis())
                contentType(ContentType.Application.Json)
                setBody(
                    """{"periods":[{"start":"0000","end":"2400","amountPerHalfHour":100,"maxAmount":7900}]}""",
                )
            }
            assertEquals(HttpStatusCode.NoContent, updated.status)
        } finally {
            queue.shutdown()
        }
    }

    @Test
    fun `updates caps independently and settles the daily cap as a single charge`() = testApplication {
        val queue = createTestDatabaseQueue()
        application { rootModule(queue, "test-token") }

        try {
            val now = System.currentTimeMillis()
            val enteredAtMs = now - 36 * 60 * 1000
            var requestedAtMs = now
            queue.login("guest", "guest", "enter", enteredAtMs)

            suspend fun updateRates(body: String, operator: String = "admin") = client.request("/admin/rates") {
                method = HttpMethod.Put
                bearerAuth("test-token")
                header("X-Operator-Id", operator)
                header("X-Request-Timestamp", requestedAtMs++)
                contentType(ContentType.Application.Json)
                setBody(body)
            }.status

            assertEquals(HttpStatusCode.Forbidden, updateRates("""{"dailyMaxAmount":100}""", "outsider"))
            assertEquals(HttpStatusCode.OK, client.request("/admin/rates").status)
            assertEquals(-1L, queue.rates().dailyMaxAmount)
            val originalPeriods = queue.rates().periods

            assertEquals(HttpStatusCode.NoContent, updateRates("""{"dailyMaxAmount":150}"""))
            assertEquals(RateConfiguration(originalPeriods, 150), queue.rates())
            assertEquals(HttpStatusCode.BadRequest, updateRates("""{"dailyMaxAmount":-2}"""))
            assertEquals(HttpStatusCode.BadRequest, updateRates("{}"))

            val newPeriods = """{"periods":[{"start":"0000","end":"2400","amountPerHalfHour":100,"maxAmount":7900}]}"""
            assertEquals(HttpStatusCode.NoContent, updateRates(newPeriods))
            val rates = client.request("/admin/rates").bodyAsText()
            assertTrue(rates.contains("\"dailyMaxAmount\":150"))
            assertTrue(rates.contains("\"maxAmount\":7900"))

            val bill = client.request("/guest/guest/bill") {
                bearerAuth("test-token")
                header("X-Operator-Id", "guest")
                header("X-Request-Timestamp", now)
            }
            assertEquals(HttpStatusCode.OK, bill.status)
            val charge = """{"startedAtMs":$enteredAtMs,"endedAtMs":$now,"amount":150,"dailyCapApplied":true}"""
            assertEquals(
                """{"userId":"guest","enteredAtMs":$enteredAtMs,"calculatedAtMs":$now,"periodCharges":[$charge],"amount":150}""",
                bill.bodyAsText(),
            )

            val logout = client.request("/guest/guest/logout") {
                method = HttpMethod.Put
                bearerAuth("test-token")
                header("X-Operator-Id", "guest")
                header("X-Request-Timestamp", now)
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            assertEquals(HttpStatusCode.OK, logout.status)
            assertEquals(
                """{"userId":"guest","enteredAtMs":$enteredAtMs,"exitedAtMs":$now,"periodCharges":[$charge],"totalAmount":150,"remainingBalance":-150}""",
                logout.bodyAsText(),
            )
            assertEquals(-150L, queue.balance("guest", "guest", now + 1).value)

            assertEquals(HttpStatusCode.NoContent, updateRates("""{"dailyMaxAmount":-1}"""))
            assertEquals(RateConfiguration(listOf(RatePeriod(0, 1440, 100, 7900)), -1), queue.rates())
        } finally {
            queue.shutdown()
        }
    }

    @Test
    fun `negative balance returns payment required on login`() = testApplication {
        val queue = createTestDatabaseQueue()
        queue.adjustBalance("guest", "admin", -100, "debt", 1_000)
        application { rootModule(queue, "test-token") }

        try {
            val response = client.request("/guest/guest/login") {
                method = HttpMethod.Put
                bearerAuth("test-token")
                header("X-Operator-Id", "guest")
                header("X-Request-Timestamp", System.currentTimeMillis())
                contentType(ContentType.Application.Json)
                setBody("""{"note":"enter"}""")
            }
            assertEquals(HttpStatusCode.PaymentRequired, response.status)

            val debts = client.request("/admin/debts") {
                method = HttpMethod.Get
                bearerAuth("test-token")
                header("X-Operator-Id", "admin")
                header("X-Request-Timestamp", System.currentTimeMillis())
            }
            assertEquals(HttpStatusCode.OK, debts.status)
            assertTrue(debts.bodyAsText().contains("\"balance\":-100"))
        } finally {
            queue.shutdown()
        }
    }

    @Test
    fun `missing rates return not found without settling logout`() = testApplication {
        val queue = createTestDatabaseQueue(seedRates = false)
        queue.login("guest", "guest", "enter", 1_000)
        application { rootModule(queue, "test-token") }

        try {
            val rates = client.request("/admin/rates") { method = HttpMethod.Get }
            assertEquals(HttpStatusCode.NotFound, rates.status)

            val bill = client.request("/guest/guest/bill") {
                method = HttpMethod.Get
                bearerAuth("test-token")
                header("X-Operator-Id", "guest")
                header("X-Request-Timestamp", System.currentTimeMillis())
            }
            assertEquals(HttpStatusCode.NotFound, bill.status)

            val logout = client.request("/guest/guest/logout") {
                method = HttpMethod.Put
                bearerAuth("test-token")
                header("X-Operator-Id", "guest")
                header("X-Request-Timestamp", System.currentTimeMillis())
                contentType(ContentType.Application.Json)
                setBody("""{"note":"leave"}""")
            }
            assertEquals(HttpStatusCode.NotFound, logout.status)
            assertEquals(1, queue.guestCount())
        } finally {
            queue.shutdown()
        }
    }

    private suspend fun DatabaseQueue.storedContact(userId: String): String? = execute {
        Balances.selectAll()
            .where { Balances.userId eq userId }
            .single()[Balances.contact]
    }
}
