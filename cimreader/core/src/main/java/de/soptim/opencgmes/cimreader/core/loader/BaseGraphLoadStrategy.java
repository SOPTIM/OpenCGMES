/*
 *    Copyright (c) 2026 SOPTIM AG
 *
 *    Licensed under the Apache License, Version 2.0 (the "License");
 *    you may not use this file except in compliance with the License.
 *    You may obtain a copy of the License at
 *
 *        http://www.apache.org/licenses/LICENSE-2.0
 *
 *    Unless required by applicable law or agreed to in writing, software
 *    distributed under the License is distributed on an "AS IS" BASIS,
 *    WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *    See the License for the specific language governing permissions and
 *    limitations under the License.
 *
 *    SPDX-License-Identifier: Apache-2.0
 */

package de.soptim.opencgmes.cimreader.core.loader;

import de.soptim.opencgmes.cimreader.core.source.ModelSource;
import de.soptim.opencgmes.cimxml.graph.FastDeltaGraph;
import de.soptim.opencgmes.cimxml.parser.CimXmlParser;
import de.soptim.opencgmes.cimxml.sparql.core.CimDatasetGraph;
import de.soptim.opencgmes.cimxml.sparql.core.LinkedCimDatasetGraph;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.apache.jena.graph.Graph;
import org.apache.jena.graph.GraphUtil;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.sparql.core.DatasetGraph;
import org.apache.jena.sparql.graph.GraphFactory;

public abstract class BaseGraphLoadStrategy implements LoadStrategy {

  private static final double DELTA_THRESHOLD = 0.35;

  protected abstract int selectReferenceIndex(List<ModelSource> sources);

  public static final Node HEADER_GRAPH = NodeFactory.createURI("urn:opencgmes:headers");

  private record LoadContext(CimXmlParser parser, Map<Node, Graph> cache,
                             Map<Node, ModelSource> sourceByModelId, DatasetGraph dataset,
                             Graph headerGraph) {
  }

  @Override
  public DatasetGraph load(List<List<ModelSource>> modelSources) throws IOException {
    var dataset = new LinkedCimDatasetGraph();
    var ctx = new LoadContext(new CimXmlParser(), new HashMap<>(),
        buildByModelIdMap(modelSources), dataset, GraphFactory.createDefaultGraph());
    for (var sources : modelSources) {
      if (!sources.isEmpty()) {
        var referenceIndex = selectReferenceIndex(sources);
        var evictions = computeEvictions(ctx, sources, referenceIndex);
        var referenceSource = sources.get(referenceIndex);
        var referenceGraph = resolveFullGraph(ctx, referenceSource);
        dataset.addGraph(referenceSource.header().getModel(), referenceGraph);
        addHeader(ctx.headerGraph(), referenceSource);
        var step = 0;
        evict(ctx, evictions, step++);
        var currentReferenceGraph = referenceGraph;
        for (int i = referenceIndex - 1; i >= 0; i--) {
          currentReferenceGraph = addGraph(ctx, sources.get(i), currentReferenceGraph);
          evict(ctx, evictions, step++);
        }
        currentReferenceGraph = referenceGraph;
        for (int i = referenceIndex + 1; i < sources.size(); i++) {
          currentReferenceGraph = addGraph(ctx, sources.get(i), currentReferenceGraph);
          evict(ctx, evictions, step++);
        }
        ctx.cache.clear();
      }
    }
    if (!dataset.isEmpty()) {
      dataset.addGraph(HEADER_GRAPH, ctx.headerGraph());
    }
    return dataset;
  }

  private Graph addGraph(LoadContext ctx, ModelSource source, Graph currentReferenceGraph)
      throws IOException {
    var graph = resolveFullGraph(ctx, source);
    var deltaGraph = buildDeltaGraph(currentReferenceGraph, graph);
    // If the delta graph is too large, we store the current graph as a full graph and set the graph as reference.
    // Otherwise, we store the delta graph.
    if (deltaGraph.isEmpty()) {
      ctx.dataset().addGraph(source.header().getModel(), graph);
      currentReferenceGraph = graph;
    } else {
      ctx.dataset().addGraph(source.header().getModel(), deltaGraph.get());
    }
    addHeader(ctx.headerGraph(), source);
    return currentReferenceGraph;
  }

  private Graph resolveFullGraph(LoadContext ctx, ModelSource source) throws IOException {
    var cached = ctx.cache().get(source.header().getModel());
    return cached != null ? cached : toFullGraph(ctx, parse(source, ctx.parser()));
  }

  private Graph toFullGraph(LoadContext ctx, CimDatasetGraph datasetGraph) throws IOException {
    var model = datasetGraph.getModelHeader().getModel();
    var cached = ctx.cache().get(model);
    if (cached != null) {
      return cached;
    }
    if (datasetGraph.isFullModel()) {
      ctx.cache().put(model, datasetGraph.getBody());
      return datasetGraph.getBody();
    }
    var predecessorSource = datasetGraph.getModelHeader().getSupersedes().stream()
        .map(ctx.sourceByModelId()::get)
        .filter(Objects::nonNull)
        .findFirst()
        .orElseThrow(() -> new IllegalStateException("No predecessor found for " + model));
    var graph = differenceModelToFullModel(datasetGraph, resolveFullGraph(ctx, predecessorSource));
    ctx.cache().put(model, graph);
    return graph;
  }

  private CimDatasetGraph parse(ModelSource hs, CimXmlParser parser) throws IOException {
    try (var in = hs.xmlSource().open()) {
      return parser.parseCimModel(in);
    }
  }

  private Graph differenceModelToFullModel(CimDatasetGraph datasetGraph, Graph fullModel) {
    var graph = GraphFactory.createDefaultGraph();
    GraphUtil.addInto(graph, fullModel);
    datasetGraph.getReverseDifferences().stream().forEach(graph::delete);
    datasetGraph.getForwardDifferences().stream().forEach(graph::add);
    return graph;
  }

  private Map<Node, ModelSource> buildByModelIdMap(List<List<ModelSource>> modelSources) {
    return modelSources.stream()
        .flatMap(List::stream)
        .collect(Collectors.toMap(
            hs -> hs.header().getModel(),
            Function.identity()));
  }

  private Optional<FastDeltaGraph> buildDeltaGraph(Graph baseGraph, Graph differenceGraph) {
    var additions = GraphFactory.createDefaultGraph();
    var deletions = GraphFactory.createDefaultGraph();
    differenceGraph.find().forEach(triple -> {
      if (!baseGraph.contains(triple)) {
        additions.add(triple);
      }
    });
    baseGraph.find().forEach(triple -> {
      if (!differenceGraph.contains(triple)) {
        deletions.add(triple);
      }
    });
    // If the number of additions and deletions is above the threshold, we return an empty optional to indicate that a full graph should be stored instead of a delta graph.
    if (additions.size() + deletions.size() >= baseGraph.size() * DELTA_THRESHOLD) {
      return Optional.empty();
    }
    return Optional.of(new FastDeltaGraph(baseGraph, additions, deletions));
  }

  private void addHeader(Graph headerGraph, ModelSource source) {
    GraphUtil.addInto(headerGraph, source.header());
  }

  private List<List<Node>> computeEvictions(LoadContext ctx, List<ModelSource> sources,
      int referenceIndex) {
    var order = new ArrayList<Integer>(sources.size());
    order.add(referenceIndex);
    for (int i = referenceIndex - 1; i >= 0; i--) {
      order.add(i);
    }
    for (int i = referenceIndex + 1; i < sources.size(); i++) {
      order.add(i);
    }
    var lastUse = new HashMap<Node, Integer>();
    for (int step = 0; step < order.size(); step++) {
      var header = sources.get(order.get(step)).header();
      lastUse.merge(header.getModel(), step, Math::max);
      for (var predecessor : header.getSupersedes()) {
        if (ctx.sourceByModelId().containsKey(predecessor)) {
          lastUse.merge(predecessor, step, Math::max);
        }
      }
    }
    var evictions = new ArrayList<List<Node>>(order.size());
    for (int i = 0; i < order.size(); i++) {
      evictions.add(new ArrayList<>());
    }
    lastUse.forEach((model, step) -> evictions.get(step).add(model));
    return evictions;
  }

  private void evict(LoadContext ctx, List<List<Node>> evictions, int step) {
    evictions.get(step).forEach(ctx.cache()::remove);
  }

}
