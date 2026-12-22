/*
 * Copyright 2026 Moderne, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.netflix.spinnaker.orca.q.handler

import com.netflix.spectator.api.NoopRegistry
import com.netflix.spinnaker.kork.core.RetrySupport
import com.netflix.spinnaker.kork.dynamicconfig.DynamicConfigService
import com.netflix.spinnaker.orca.DefaultStageResolver
import com.netflix.spinnaker.orca.TaskResolver
import com.netflix.spinnaker.orca.api.pipeline.Task
import com.netflix.spinnaker.orca.api.pipeline.graph.StageDefinitionBuilder
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.RUNNING
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.STOPPED
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionStatus.SUCCEEDED
import com.netflix.spinnaker.orca.api.pipeline.models.ExecutionType.PIPELINE
import com.netflix.spinnaker.orca.api.pipeline.models.PipelineExecution
import com.netflix.spinnaker.orca.api.pipeline.models.StageExecution
import com.netflix.spinnaker.orca.api.test.pipeline
import com.netflix.spinnaker.orca.api.test.stage
import com.netflix.spinnaker.orca.api.test.task
import com.netflix.spinnaker.orca.lock.NoOpRunOnLockAcquired
import com.netflix.spinnaker.orca.lock.RetriableLock
import com.netflix.spinnaker.orca.pipeline.CompoundExecutionOperator
import com.netflix.spinnaker.orca.pipeline.DefaultStageDefinitionBuilderFactory
import com.netflix.spinnaker.orca.pipeline.RestrictExecutionDuringTimeWindow
import com.netflix.spinnaker.orca.pipeline.persistence.InMemoryExecutionRepository
import com.netflix.spinnaker.orca.pipeline.tasks.WaitTask
import com.netflix.spinnaker.orca.pipeline.util.ContextParameterProcessor
import com.netflix.spinnaker.orca.q.CompleteStage
import com.netflix.spinnaker.orca.q.CompleteTask
import com.netflix.spinnaker.orca.q.QueueExecutionRunner
import com.netflix.spinnaker.orca.q.RescheduleExecution
import com.netflix.spinnaker.orca.q.RunTask
import com.netflix.spinnaker.orca.q.StageDefinitionBuildersProvider
import com.netflix.spinnaker.orca.q.StageLevel
import com.netflix.spinnaker.orca.q.StartTask
import com.netflix.spinnaker.orca.q.TasksProvider
import com.netflix.spinnaker.q.Message
import com.netflix.spinnaker.q.MessageHandler
import com.netflix.spinnaker.q.Queue
import com.netflix.spinnaker.q.QueueCallback
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.springframework.core.env.StandardEnvironment
import java.time.Clock
import java.time.Duration
import java.time.temporal.TemporalAmount
import java.util.Calendar
import java.util.TimeZone

class ExecutionWindowSkipRaceTest {

  private val queue = ScriptedQueue()
  private val repository = InMemoryExecutionRepository()
  private val clock = Clock.systemUTC()
  private val suspendTask = suspendExecutionDuringTimeWindowTask()
  private val waitTask = WaitTask(clock)
  private val taskResolver = TaskResolver(TasksProvider(listOf(suspendTask, waitTask)))
  private val stageDefinitionBuilderFactory = DefaultStageDefinitionBuilderFactory(
    DefaultStageResolver(StageDefinitionBuildersProvider(listOf(RestrictExecutionDuringTimeWindow(), PipelineStage())))
  )
  private val contextParameterProcessor = ContextParameterProcessor()
  private val retrySupport = RetrySupport()
  private val retriableLock = RetriableLock(NoOpRunOnLockAcquired(), retrySupport)
  private val operator = CompoundExecutionOperator(repository, QueueExecutionRunner(queue), retrySupport, retriableLock)

  private val handlers: List<MessageHandler<*>> = listOf(
    RescheduleExecutionHandler(queue, repository, taskResolver),
    RunTaskHandler(
      queue,
      repository,
      mock(),
      stageDefinitionBuilderFactory,
      contextParameterProcessor,
      taskResolver,
      clock,
      emptyList(),
      emptyList(),
      NoopRegistry(),
      DynamicConfigService.NOOP,
      retriableLock
    ),
    CompleteTaskHandler(queue, repository, stageDefinitionBuilderFactory, contextParameterProcessor, mock(), clock, NoopRegistry()),
    StartTaskHandler(queue, repository, contextParameterProcessor, stageDefinitionBuilderFactory, mock(), taskResolver, clock, StandardEnvironment()),
    CompleteStageHandler(queue, repository, mock(), mock(), clock, emptyList(), contextParameterProcessor, NoopRegistry(), stageDefinitionBuilderFactory)
  )

  @Test
  fun `skipping a second window does not fail a window whose skip was already handled`() {
    // given
    val execution = fanoutWithTwoWaitingWindows()
    val windowA = execution.window("tenantA")
    val suspendA = windowA.task("suspendExecutionDuringTimeWindow").id
    val jitterA = windowA.task("waitForJitter").id

    skipRemainingWait(windowA)
    deliver<RunTask> { it.stageId == windowA.id && it.taskId == suspendA }
    assertThat(windowA.task("suspendExecutionDuringTimeWindow").status).isEqualTo(RUNNING)
    assertThat(queue.pending).noneMatch { it is RunTask && it.stageId == windowA.id }

    // when
    skipRemainingWait(execution.window("tenantB"))
    val duplicateRunTaskQueued = queue.pending.any { it is RunTask && it.stageId == windowA.id && it.taskId == suspendA }
    deliver<CompleteTask> { it.stageId == windowA.id && it.taskId == suspendA }
    deliver<RunTask> { it.stageId == windowA.id && it.taskId == suspendA }
    deliver<StartTask> { it.stageId == windowA.id && it.taskId == jitterA }
    deliver<RunTask> { it.stageId == windowA.id && it.taskId == jitterA }
    deliver<CompleteTask> { it.stageId == windowA.id && it.taskId == jitterA }
    deliver<CompleteTask> { it.stageId == windowA.id && it.taskId == suspendA }
    deliver<StartTask> { it.stageId == windowA.id && it.taskId == jitterA }
    deliver<CompleteStage> { it.stageId == windowA.id }
    drainStagesOf(execution.stage("tenantA"))

    // then
    assertThat(duplicateRunTaskQueued).isTrue()
    assertWindowCompletedCleanly(execution, "tenantA")
  }

  @Test
  fun `skipping a second window does not fail a window whose skip is still being handled`() {
    // given
    val execution = fanoutWithTwoWaitingWindows()
    val windowA = execution.window("tenantA")
    val suspendA = windowA.task("suspendExecutionDuringTimeWindow").id
    val jitterA = windowA.task("waitForJitter").id

    skipRemainingWait(windowA)
    deliver<RunTask> { it.stageId == windowA.id && it.taskId == suspendA }

    // when
    skipRemainingWait(execution.window("tenantB"))
    val duplicateRunTaskQueued = queue.pending.any { it is RunTask && it.stageId == windowA.id && it.taskId == suspendA }
    val inFlightCompleteTask = queue.take<CompleteTask> { it.stageId == windowA.id && it.taskId == suspendA }!!
    deliver<RunTask> { it.stageId == windowA.id && it.taskId == suspendA }
    handle(inFlightCompleteTask)
    deliver<StartTask> { it.stageId == windowA.id && it.taskId == jitterA }
    deliver<RunTask> { it.stageId == windowA.id && it.taskId == jitterA }
    deliver<CompleteTask> { it.stageId == windowA.id && it.taskId == jitterA }
    deliver<CompleteTask> { it.stageId == windowA.id && it.taskId == suspendA }
    deliver<StartTask> { it.stageId == windowA.id && it.taskId == jitterA }
    deliver<CompleteStage> { it.stageId == windowA.id }
    drainStagesOf(execution.stage("tenantA"))

    // then
    assertThat(duplicateRunTaskQueued).isTrue()
    assertWindowCompletedCleanly(execution, "tenantA")
  }

  private fun assertWindowCompletedCleanly(execution: PipelineExecution, tenant: String) {
    val window = execution.window(tenant)
    val parent = execution.stage(tenant)
    assertThat(window.tasks.map { it.status }).containsOnly(SUCCEEDED)
    assertThat(window.status)
      .describedAs(
        "window stage (skipRemainingWait=%s, tasks %s), parent stage %s (tasks %s)",
        window.context["skipRemainingWait"],
        window.tasks.map { "${it.name}=${it.status}" },
        parent.status,
        parent.tasks.map { "${it.name}=${it.status}" }
      )
      .isEqualTo(SUCCEEDED)
    assertThat(parent.status).isNotEqualTo(STOPPED)
  }

  private fun skipRemainingWait(window: StageExecution) {
    operator.updateStage(PIPELINE, window.execution.id, window.id) { it.context["skipRemainingWait"] = true }
    deliver<RescheduleExecution> { true }
  }

  private inline fun <reified M : Message> deliver(noinline predicate: (M) -> Boolean) {
    queue.take(predicate)?.let(::handle)
  }

  private fun handle(message: Message) =
    handlers.first { it.messageType.isInstance(message) }.invoke(message)

  private fun drainStagesOf(parent: StageExecution) {
    val stageIds = parent.execution.stages.filter { it.id == parent.id || it.parentStageId == parent.id }.map { it.id }.toSet()
    while (true) {
      val next = queue.pending.firstOrNull { message ->
        handlers.any { it.messageType.isInstance(message) && it !is RescheduleExecutionHandler } &&
          (message as? StageLevel)?.stageId in stageIds
      } ?: return
      queue.pending.remove(next)
      handle(next)
    }
  }

  private fun fanoutWithTwoWaitingWindows(): PipelineExecution {
    val execution = pipeline {
      application = "fanout"
      status = RUNNING
      listOf("tenantA", "tenantB").forEach { tenant ->
        val parent = stage {
          refId = tenant
          name = tenant
          type = "pipeline"
          status = RUNNING
          context["failPipeline"] = false
          context["completeOtherBranchesThenFail"] = true
          context["restrictExecutionDuringTimeWindow"] = true
          task {
            id = "1"
            name = "startPipeline"
            implementingClass = "startPipeline"
            isStageStart = true
          }
          task {
            id = "2"
            name = "monitorPipeline"
            implementingClass = "monitorPipeline"
            isStageEnd = true
          }
        }
        parent.stage {
          name = "restrictExecutionDuringTimeWindow"
          type = RestrictExecutionDuringTimeWindow.TYPE
          status = RUNNING
          context.putAll(windowContext())
          task {
            id = "1"
            name = "suspendExecutionDuringTimeWindow"
            implementingClass = suspendTask.extensionClass.canonicalName
            status = RUNNING
            startTime = clock.millis()
            isStageStart = true
          }
          task {
            id = "2"
            name = "waitForJitter"
            implementingClass = WaitTask::class.java.canonicalName
            isStageEnd = true
          }
        }
      }
    }
    repository.store(execution)
    execution.stages
      .filter { it.type == RestrictExecutionDuringTimeWindow.TYPE }
      .forEach { queue.push(RunTask(PIPELINE, execution.id, execution.application, it.id, "1", suspendTask.javaClass), Duration.ofSeconds(30)) }
    return execution
  }

  private fun windowContext(): Map<String, Any> {
    val tomorrow = Calendar.getInstance(TimeZone.getTimeZone("UTC")).get(Calendar.DAY_OF_WEEK) % 7 + 1
    return mapOf(
      "restrictedExecutionWindow" to mapOf(
        "days" to listOf(tomorrow),
        "whitelist" to listOf(mapOf("startHour" to 0, "startMin" to 0, "endHour" to 23, "endMin" to 59)),
        "jitter" to mapOf("enabled" to true, "maxDelay" to 600, "minDelay" to 0, "skipManual" to false)
      ),
      "waitTime" to 300
    )
  }

  private fun PipelineExecution.stage(tenant: String) = stages.first { it.refId == tenant }

  private fun PipelineExecution.window(tenant: String) = stages.first { it.parentStageId == stage(tenant).id }

  private fun StageExecution.task(name: String) = tasks.first { it.name == name }

  private fun suspendExecutionDuringTimeWindowTask(): Task {
    val type = Class.forName("${RestrictExecutionDuringTimeWindow::class.java.name}\$SuspendExecutionDuringTimeWindowTask")
    val task = type.getDeclaredConstructor().apply { isAccessible = true }.newInstance() as Task
    type.getDeclaredField("timeZoneId").apply { isAccessible = true }.set(task, "UTC")
    return task
  }

  private class PipelineStage : StageDefinitionBuilder

  private class ScriptedQueue : Queue {
    val pending = mutableListOf<Message>()

    inline fun <reified M : Message> take(predicate: (M) -> Boolean): M? =
      pending.filterIsInstance<M>().firstOrNull(predicate)?.also { pending.remove(it) }

    override fun push(message: Message, delay: TemporalAmount) {
      pending.remove(message)
      pending.add(message)
    }

    override fun ensure(message: Message, delay: TemporalAmount) {
      if (message !in pending) {
        pending.add(message)
      }
    }

    override fun reschedule(message: Message, delay: TemporalAmount) {}

    override fun poll(callback: QueueCallback) = throw UnsupportedOperationException()

    override fun poll(maxMessages: Int, callback: QueueCallback) = throw UnsupportedOperationException()

    override val ackTimeout: TemporalAmount = Duration.ofMinutes(1)

    override val deadMessageHandlers = emptyList<(Queue, Message) -> Unit>()

    override val canPollMany = false
  }
}
