package com.jitunicornfx.insightvm.mcp

import com.jitunicornfx.insightvm.mcp.testutil.InMemoryTransport
import com.jitunicornfx.insightvm.mcp.testutil.testConfig
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.LoggingMessageNotification
import io.modelcontextprotocol.kotlin.sdk.types.Method
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.PrintStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The process's one update: checked and installed without waiting for a client, then reported to
 * each session. The check and the installer are stand-ins throughout, so nothing is downloaded.
 */
class UpdateRunTest {

    private val realErr = System.err
    private val errBuf = ByteArrayOutputStream()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val config = testConfig(filter = ToolFilter(tags = setOf("Root"))).copy(autoUpdateDisabled = false)
    private val available = UpdateChecker.Result(updateAvailable = true, currentVersion = "0.2.1", latestVersion = "9.9.9")
    private val staged = UpdateInstaller.Outcome.Staged("9.9.9", "/nowhere/app.jar.1.new", "a".repeat(64), "b".repeat(64))
    private val installed = UpdateInstaller.Outcome.Installed("9.9.9", "/nowhere/app.jar")

    @BeforeTest
    fun captureStderr() {
        UpdateStatus.reset()
        System.setErr(PrintStream(errBuf, true, "UTF-8"))
    }

    @AfterTest
    fun restore() {
        System.setErr(realErr)
        scope.cancel()
        UpdateStatus.reset()
    }

    private fun stderr() = errBuf.toString("UTF-8")

    private fun mockClient() =
        Rapid7Client(config, consoleEngine = MockEngine { respond("{}") }, cloudEngine = MockEngine { respond("{}") })

    private fun checkReporting(result: UpdateChecker.Result): CoroutineScope.(Config) -> Deferred<UpdateChecker.Result>? =
        { CompletableDeferred(result) }

    private fun awaitTrue(timeoutMillis: Long = 10_000, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    /** Connect a client to a new server that reports on [update]; the messages of its notices, in order. */
    private suspend fun noticesTo(update: UpdateRun): Channel<String> {
        val server = buildInsightVmServer(mockClient(), config).server
        val (clientTransport, serverTransport) = InMemoryTransport.createLinkedPair()
        val messages = Channel<String>(Channel.UNLIMITED)
        val client = Client(Implementation("test-client", "1.0"))
        client.setNotificationHandler<LoggingMessageNotification>(Method.Defined.NotificationsMessage) { n ->
            messages.trySend(n.params.data.jsonObject["message"]!!.jsonPrimitive.content)
            CompletableDeferred(Unit)
        }
        coroutineScope {
            launch { client.connect(clientTransport) }
            val session = server.createSession(serverTransport)
            launch { server.deliverUpdate(session, update) }
        }
        return messages
    }

    /**
     * Regression: installation was started by a session's `initialized`, which a client of the stateless
     * protocol never sends, so its server never updated itself.
     */
    @Test
    fun `stdio installs a release although no client ever initializes`() {
        val installs = AtomicInteger()
        val input = PipedInputStream()
        val feed = PipedOutputStream(input)
        val runner = Thread {
            runStdio(mockClient(), config, PrintStream(ByteArrayOutputStream()), input, checkReporting(available)) { _, _ ->
                installs.incrementAndGet()
                installed
            }
        }
        runner.start()
        assertTrue(awaitTrue { UpdateStatus.active.installState == UpdateStatus.InstallState.INSTALLED }, stderr())
        feed.close()
        runner.join(10_000)
        assertFalse(runner.isAlive)
        assertEquals(1, installs.get())
        assertContains(stderr(), "Installed 9.9.9; restart to run it.")
    }

    @Test
    fun `http attempts the install although nobody has connected`() {
        // The release names no asset, so the real installer refuses it before any download.
        val runtime = buildHttpRuntime(mockClient(), config, "127.0.0.1", 0, checkReporting(available))
        try {
            assertTrue(awaitTrue { UpdateStatus.active.installState == UpdateStatus.InstallState.FAILED }, stderr())
            assertContains(UpdateStatus.active.failureReason!!, "no verifiable .jar asset")
        } finally {
            runtime.shutdown()
        }
    }

    /** Regression: shutdown only cancelled, so the JVM could exit before a stopped download removed its file. */
    @Test
    fun `http shutdown waits for cancelled update work to tidy up`() {
        val started = CountDownLatch(1)
        val tidied = AtomicBoolean(false)
        val runtime = buildHttpRuntime(mockClient(), config, "127.0.0.1", 0, {
            async {
                try {
                    started.countDown()
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) { delay(300) }
                    tidied.set(true)
                }
            }
        })
        assertTrue(started.await(10, TimeUnit.SECONDS))
        runtime.shutdown()
        assertTrue(tidied.get())
        runtime.shutdown() // the exit hook may call it again
    }

    /** Regression: over HTTP the log said "update it manually" without naming a version, or nothing at all. */
    @Test
    fun `http logs the available version once although nobody has connected and installing is disabled`() {
        val manual = config.copy(autoUpdateDisabled = true)
        val runtime = buildHttpRuntime(mockClient(), manual, "127.0.0.1", 0, checkReporting(available))
        try {
            assertTrue(awaitTrue { "update it manually" in stderr() }, stderr())
            assertEquals(1, stderr().split(available.message()).size - 1, stderr())
            assertEquals(UpdateStatus.InstallState.DISABLED, UpdateStatus.active.installState)
        } finally {
            runtime.shutdown()
        }
    }

    @Test
    fun `a disabled or needless install never reaches the installer`() = runBlocking {
        val installs = AtomicInteger()
        val install: InstallUpdate = { _, _ -> installs.incrementAndGet(); installed }

        val disabled = scope.startUpdate(config.copy(autoUpdateDisabled = true), CompletableDeferred(available), install)!!
        assertEquals(null, withTimeout(5_000) { disabled.outcome.await() })
        val upToDate = UpdateChecker.Result(updateAvailable = false, currentVersion = "0.2.1", latestRelease = "0.2.1")
        assertEquals(null, withTimeout(5_000) { scope.startUpdate(config, CompletableDeferred(upToDate), install)!!.outcome.await() })
        assertEquals(null, scope.startUpdate(config, null, install))
        assertEquals(0, installs.get())
    }

    @Test
    fun `every session is told of the release and then of the one install`() = runBlocking {
        val installs = AtomicInteger()
        val finish = CompletableDeferred<Unit>()
        val update = scope.startUpdate(config, CompletableDeferred(available)) { _, _ ->
            installs.incrementAndGet()
            finish.await()
            installed
        }!!

        launch { delay(200); finish.complete(Unit) }
        repeat(2) {
            val notices = noticesTo(update)
            assertContains(withTimeout(5_000) { notices.receive() }, "is available: 9.9.9")
            assertContains(withTimeout(5_000) { notices.receive() }, "9.9.9 has been installed")
        }
        assertEquals(1, installs.get())
    }

    @Test
    fun `a session that starts after the stage was lost is not told it will be applied`() = runBlocking {
        val update = scope.startUpdate(config, CompletableDeferred(available)) { _, onStaged -> onStaged(staged); staged }!!
        withTimeout(5_000) { update.outcome.await() }
        UpdateStatus.markStagedLost()

        val notices = noticesTo(update)
        withTimeout(5_000) { notices.receive() }
        assertContains(withTimeout(5_000) { notices.receive() }, UpdateStatus.STAGED_LOST_REASON)
    }

    /**
     * Regression: the scope was cancelled without being joined, so the process could exit after an
     * update was verified and before its shutdown hook was registered.
     */
    @Test
    fun `stdio waits at exit for a verified stage to be handed over`() {
        val started = CompletableDeferred<Unit>()
        val input = PipedInputStream()
        val feed = PipedOutputStream(input)
        var stateAtExit: UpdateStatus.InstallState? = null
        val runner = Thread {
            runStdio(mockClient(), config, PrintStream(ByteArrayOutputStream()), input, checkReporting(available)) { _, onStaged ->
                withContext(NonCancellable) {
                    started.complete(Unit)
                    delay(1_000) // still verifying while the client goes away
                    onStaged(staged)
                }
                staged
            }
            stateAtExit = UpdateStatus.active.installState
        }
        runner.start()
        runBlocking { withTimeout(10_000) { started.await() } }
        feed.close()
        runner.join(10_000)
        assertFalse(runner.isAlive)
        assertEquals(UpdateStatus.InstallState.STAGED, stateAtExit)
    }

    @Test
    fun `stdio stops a download at exit, and never waits long for an install that will not stop`() {
        for (stubborn in listOf(false, true)) {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val input = PipedInputStream()
            val feed = PipedOutputStream(input)
            val runner = Thread {
                runStdio(mockClient(), config, PrintStream(ByteArrayOutputStream()), input, checkReporting(available)) { _, _ ->
                    started.complete(Unit)
                    if (stubborn) withContext(NonCancellable) { release.await() } else awaitCancellation()
                    installed
                }
            }
            runner.start()
            runBlocking { withTimeout(10_000) { started.await() } }
            feed.close()
            runner.join(UPDATE_STOP_WAIT_MILLIS + 5_000)
            assertFalse(runner.isAlive, "stubborn=$stubborn")
            release.complete(Unit)
        }
    }
}
