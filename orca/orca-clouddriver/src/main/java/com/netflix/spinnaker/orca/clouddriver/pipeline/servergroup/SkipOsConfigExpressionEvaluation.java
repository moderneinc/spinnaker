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

package com.netflix.spinnaker.orca.clouddriver.pipeline.servergroup;

import com.netflix.spinnaker.kork.expressions.ExpressionEvaluationSummary;
import com.netflix.spinnaker.orca.api.pipeline.models.StageExecution;
import com.netflix.spinnaker.orca.pipeline.ExpressionAwareStageDefinitionBuilder;
import com.netflix.spinnaker.orca.pipeline.util.ContextParameterProcessor;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.annotation.Nonnull;

public final class SkipOsConfigExpressionEvaluation {

  private static final String SKIP_EXPRESSION_EVALUATION = "skipExpressionEvaluation";
  private static final String OS_CONFIG = "osConfig";
  private static final String CLUSTER = "cluster";
  private static final String CLUSTERS = "clusters";

  private SkipOsConfigExpressionEvaluation() {}

  public static boolean processExpressions(
      @Nonnull ExpressionAwareStageDefinitionBuilder builder,
      @Nonnull StageExecution stage,
      @Nonnull ContextParameterProcessor contextParameterProcessor,
      @Nonnull ExpressionEvaluationSummary summary) {
    Map<String, Object> context = stage.getContext();
    boolean stageSkips = skips(context);
    boolean topLevel = stageSkips && context.containsKey(OS_CONFIG);

    Object detachedClusterOsConfig = null;
    boolean clusterDetached = false;
    if (hasOsConfigToKeep(context.get(CLUSTER), stageSkips)) {
      Map<String, Object> cluster = copy(context.get(CLUSTER));
      detachedClusterOsConfig = cluster.remove(OS_CONFIG);
      clusterDetached = true;
      context.put(CLUSTER, cluster);
    }

    Map<Integer, Object> detachedClustersOsConfig = new HashMap<>();
    if (context.get(CLUSTERS) instanceof List<?> clusters) {
      List<Object> withoutOsConfig = new ArrayList<>(clusters);
      for (int i = 0; i < withoutOsConfig.size(); i++) {
        if (hasOsConfigToKeep(withoutOsConfig.get(i), stageSkips)) {
          Map<String, Object> cluster = copy(withoutOsConfig.get(i));
          detachedClustersOsConfig.put(i, cluster.remove(OS_CONFIG));
          withoutOsConfig.set(i, cluster);
        }
      }
      if (!detachedClustersOsConfig.isEmpty()) {
        context.put(CLUSTERS, withoutOsConfig);
      }
    }

    if (!topLevel && !clusterDetached && detachedClustersOsConfig.isEmpty()) {
      return true;
    }

    builder.processDefaultEntries(
        stage, contextParameterProcessor, summary, topLevel ? List.of(OS_CONFIG) : List.of());

    if (clusterDetached) {
      Map<String, Object> cluster = copy(context.get(CLUSTER));
      cluster.put(OS_CONFIG, detachedClusterOsConfig);
      context.put(CLUSTER, cluster);
    }
    if (!detachedClustersOsConfig.isEmpty()) {
      List<Object> clusters = new ArrayList<>((List<?>) context.get(CLUSTERS));
      detachedClustersOsConfig.forEach(
          (i, osConfig) -> {
            Map<String, Object> cluster = copy(clusters.get(i));
            cluster.put(OS_CONFIG, osConfig);
            clusters.set(i, cluster);
          });
      context.put(CLUSTERS, clusters);
    }
    return false;
  }

  private static boolean hasOsConfigToKeep(Object cluster, boolean stageSkips) {
    return cluster instanceof Map<?, ?> map
        && map.containsKey(OS_CONFIG)
        && (stageSkips || skips(map));
  }

  private static boolean skips(Map<?, ?> map) {
    return Boolean.TRUE.equals(map.get(SKIP_EXPRESSION_EVALUATION));
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> copy(Object map) {
    return new LinkedHashMap<>((Map<String, Object>) map);
  }
}
