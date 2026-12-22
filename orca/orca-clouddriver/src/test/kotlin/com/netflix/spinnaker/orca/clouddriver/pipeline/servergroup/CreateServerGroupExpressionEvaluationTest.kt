/*
 * Copyright 2026 Moderne, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.netflix.spinnaker.orca.clouddriver.pipeline.servergroup

import com.netflix.spinnaker.orca.api.pipeline.models.StageExecution
import com.netflix.spinnaker.orca.api.test.pipeline
import com.netflix.spinnaker.orca.api.test.stage
import com.netflix.spinnaker.orca.clouddriver.pipeline.cluster.RollbackClusterStage
import com.netflix.spinnaker.orca.kato.pipeline.ParallelDeployStage
import com.netflix.spinnaker.orca.pipeline.StageDefinitionBuilderFactory
import com.netflix.spinnaker.orca.pipeline.expressions.PipelineExpressionEvaluator.SUMMARY
import com.netflix.spinnaker.orca.pipeline.graph.StageGraphBuilderImpl
import com.netflix.spinnaker.orca.pipeline.util.ContextParameterProcessor
import com.netflix.spinnaker.orca.q.handler.ExpressionAware
import dev.minutest.junit.JUnit5Minutests
import dev.minutest.rootContext
import io.mockk.mockk
import strikt.api.expectThat
import strikt.assertions.isEqualTo
import strikt.assertions.isNull

class CreateServerGroupExpressionEvaluationTest : JUnit5Minutests {

  private val customData = "license:\n  private-key: \${cli-license-private-key}\n"

  fun tests() = rootContext<Fixture> {
    fixture { Fixture() }

    test("skipExpressionEvaluation on the cluster keeps osConfig verbatim on the deploy stage and its createServerGroup stage") {
      // given
      val deploy = deployStage(
        cluster = azureCluster() + mapOf("skipExpressionEvaluation" to true)
      )

      // when
      deploy.withMergedContext()
      val child = createServerGroupStageOf(deploy)
      child.withMergedContext()
      child.flattenCluster()
      child.withMergedContext()
      deploy.withMergedContext()

      // then
      expectThat(deploy.context[SUMMARY]).isNull()
      expectThat(deploy.cluster()["osConfig"]).isEqualTo(mapOf("customData" to customData))
      expectThat(deploy.cluster()["freeFormDetails"]).isEqualTo("ABC")
      expectThat(child.context[SUMMARY]).isNull()
      expectThat(child.context["osConfig"]).isEqualTo(mapOf("customData" to customData))
      expectThat(child.context["freeFormDetails"]).isEqualTo("ABC")
    }

    test("skipExpressionEvaluation on the deploy stage keeps osConfig of every cluster verbatim") {
      // given
      val deploy = deployStage(
        cluster = azureCluster(),
        stageContext = mapOf("skipExpressionEvaluation" to true)
      )

      // when
      deploy.withMergedContext()
      val child = createServerGroupStageOf(deploy)
      child.withMergedContext()
      child.flattenCluster()
      child.withMergedContext()

      // then
      expectThat(deploy.context[SUMMARY]).isNull()
      expectThat(deploy.cluster()["osConfig"]).isEqualTo(mapOf("customData" to customData))
      expectThat(child.context[SUMMARY]).isNull()
      expectThat(child.context["osConfig"]).isEqualTo(mapOf("customData" to customData))
    }

    test("osConfig is evaluated when skipExpressionEvaluation is not set") {
      // given
      val deploy = deployStage(
        cluster = azureCluster() + mapOf("osConfig" to mapOf("customData" to "\${'abc'.toUpperCase()}"))
      )

      // when
      deploy.withMergedContext()
      val child = createServerGroupStageOf(deploy)
      child.withMergedContext()

      // then
      expectThat(deploy.cluster()["osConfig"]).isEqualTo(mapOf("customData" to "ABC"))
      @Suppress("UNCHECKED_CAST")
      expectThat((child.context["cluster"] as Map<String, Any?>)["osConfig"]).isEqualTo(mapOf("customData" to "ABC"))
    }
  }

  private fun azureCluster(): Map<String, Any?> = mapOf(
    "account" to "moderne-azure",
    "region" to "westus",
    "cloudProvider" to "azure",
    "freeFormDetails" to "\${'abc'.toUpperCase()}",
    "osConfig" to mapOf("customData" to customData)
  )

  private fun deployStage(cluster: Map<String, Any?>, stageContext: Map<String, Any?> = emptyMap()): StageExecution =
    pipeline {
      spelEvaluator = "v4"
      stage {
        refId = "1"
        type = ParallelDeployStage.PIPELINE_CONFIG_TYPE
        context.putAll(stageContext)
        context["clusters"] = listOf(cluster)
      }
    }.stageByRef("1")

  private fun createServerGroupStageOf(deploy: StageExecution): StageExecution {
    val graph = StageGraphBuilderImpl.beforeStages(deploy)
    ParallelDeployStage().beforeStages(deploy, graph)
    return graph.build().single()
  }

  @Suppress("UNCHECKED_CAST")
  private fun StageExecution.cluster(): Map<String, Any?> =
    (context["clusters"] as List<Map<String, Any?>>).single()

  @Suppress("UNCHECKED_CAST")
  private fun StageExecution.flattenCluster() {
    context.putAll(context.remove("cluster") as Map<String, Any?>)
  }

  class Fixture : ExpressionAware {
    override val contextParameterProcessor = ContextParameterProcessor()
    override val stageDefinitionBuilderFactory = StageDefinitionBuilderFactory { execution ->
      when (execution.type) {
        ParallelDeployStage.PIPELINE_CONFIG_TYPE -> ParallelDeployStage()
        CreateServerGroupStage.PIPELINE_CONFIG_TYPE ->
          CreateServerGroupStage(mockk(), RollbackClusterStage(), DestroyServerGroupStage(mockk()), mockk())
        else -> throw IllegalArgumentException("Test factory can't make \"${execution.type}\" stages.")
      }
    }
  }
}
