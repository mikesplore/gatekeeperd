package com.gatekeeper.deployment

import com.gatekeeper.feature.deployment.data.process.HostDeploymentCommandRunner
import com.gatekeeper.core.ports.ProcessResult
import com.gatekeeper.core.ports.ProcessRunner
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class HostDeploymentCommandRunnerTest {
    private val runner = HostDeploymentCommandRunner()

    @Test
    fun `run streams merged command output and passes environment and stdin`() {
        val lines = mutableListOf<String>()
        runner.run(
            command = listOf("sh", "-c", "read value; printf '%s:%s\\n' \"\$value\" \"\$DEPLOYMENT_RUNNER_TEST\"; printf 'stderr-line\\n' >&2"),
            directory = Path.of("."),
            environment = mapOf("DEPLOYMENT_RUNNER_TEST" to "env-value"),
            stdin = "input-value\n",
            checkCancelled = {},
            onOutput = lines::add
        )

        assertEquals(setOf("input-value:env-value", "stderr-line"), lines.toSet())
    }

    @Test
    fun `run fails when command exits unsuccessfully`() {
        val error = assertFailsWith<IllegalStateException> {
            runner.run(listOf("sh", "-c", "exit 7"), Path.of("."), checkCancelled = {})
        }

        assertEquals("Command failed: sh", error.message)
    }

    @Test
    fun `output returns command stdout`() {
        assertEquals("revision", runner.output(listOf("sh", "-c", "printf revision"), Path.of(".")))
    }

    @Test
    fun `streamed deployment commands use a finite timeout`() {
        var timeout = Long.MAX_VALUE
        val processRunner = object : ProcessRunner {
            override fun run(
                command: List<String>,
                workingDirectory: Path?,
                environment: Map<String, String>,
                stdin: String?
            ) = ProcessResult(0, "", "")

            override fun runStreaming(
                command: List<String>,
                workingDirectory: Path?,
                environment: Map<String, String>,
                stdin: String?,
                timeoutMillis: Long,
                onOutput: (String) -> Unit,
                checkCancelled: () -> Unit
            ): ProcessResult {
                timeout = timeoutMillis
                return ProcessResult(0, "", "")
            }
        }
        val boundedRunner = HostDeploymentCommandRunner(processRunner)

        boundedRunner.run(listOf("docker", "build"), Path.of("."), checkCancelled = {})

        assertEquals(6 * 60 * 60 * 1000L, timeout)
    }
}
