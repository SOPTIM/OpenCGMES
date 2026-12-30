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

package de.soptim.opencgmes.cimxmlcli;

import de.soptim.opencgmes.cimxml.parser.CimXmlParser;
import de.soptim.opencgmes.cimxml.parser.RdfXmlParser;
import de.soptim.opencgmes.cimxml.sparql.core.CimDatasetGraph;
import de.soptim.opencgmes.cimxml.sparql.core.CimDifferenceModels;
import de.soptim.opencgmes.cimxml.writer.CimXmlWriter;
import de.soptim.opencgmes.cimxmlcli.model.CimXmlModelReader;
import de.soptim.opencgmes.cimxmlcli.model.CountingErrorHandler;
import de.soptim.opencgmes.cimxmlcli.model.ParsedModel;
import de.soptim.opencgmes.cimxmlcli.progress.ProgressListener;
import de.soptim.opencgmes.cimxmlcli.schema.CimXmlSchemaLoader;
import de.soptim.opencgmes.cimxmlcli.source.FileTreeSourceIterator;
import de.soptim.opencgmes.cimxmlcli.source.FileTreeSourceProvider;
import de.soptim.opencgmes.cimxmlcli.source.SourceException;
import de.soptim.opencgmes.cimxmlcli.util.Exceptions;
import de.soptim.opencgmes.cimxmlcli.validation.ConversionException;
import de.soptim.opencgmes.cimxmlcli.validation.Problem;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import org.apache.jena.graph.Node;

/** Reads the common base once, then converts one input at a time into a staging directory. */
final class DifferenceBatch {
  private final boolean create;
  private final ProgressListener progress;
  private final CimXmlParser parser;
  private final CimXmlModelReader reader;
  private final CimDifferenceModels converter;
  private final Set<Node> ids = new HashSet<>();

  DifferenceBatch(boolean create, ProgressListener progress) {
    this.create = create;
    this.progress = progress;
    var warnings = new CountingErrorHandler(progress.showsWarningMessages());
    parser = new CimXmlParser(warnings);
    reader = new CimXmlModelReader(parser, warnings);
    converter = new CimDifferenceModels(parser.getCimProfileRegistry());
  }

  List<String> convert(Path schema, Path basePath, List<Path> inputs, Path output)
      throws IOException, SourceException, ConversionException {
    var problems = new ArrayList<Problem>();
    Cimxml2JsonLdConverter.loadSchemas(
        schema,
        new FileTreeSourceProvider(".rdf"),
        new CimXmlSchemaLoader(new RdfXmlParser(), parser.getCimProfileRegistry()),
        progress,
        problems);
    if (!problems.isEmpty()) {
      throw new ConversionException(problems);
    }
    var base = read(basePath, true);
    var names = new CopyOnWriteArrayList<String>();
    var parent =
        Objects.requireNonNull(output.toAbsolutePath().getParent(), "output must not be a root");
    Files.createDirectories(parent);
    // The move preserves permissions. Use normal directory defaults, not owner-only temp mode.
    var stage = Files.createDirectory(parent.resolve(".cimxml-" + UUID.randomUUID()));
    // finally does not run on Ctrl+C or docker stop
    var cleanup = new Thread(() -> discard(stage, names), "cimxml-difference-cleanup");
    try {
      Runtime.getRuntime().addShutdownHook(cleanup);
      if (create) {
        var name = Objects.requireNonNull(basePath.getFileName()).toString();
        names.add(name);
        copyBase(basePath, stage.resolve(name));
      }
      for (var input : inputs) {
        var name = outputName(Objects.requireNonNull(input.getFileName()).toString());
        if (names.stream().anyMatch(name::equalsIgnoreCase)) {
          throw new SourceException(Problem.of(input.toString(), "duplicate output name: " + name));
        }
        names.add(name);
        convertOne(base, basePath, input, stage.resolve(name));
      }
      // Move siblings without REPLACE_EXISTING: a destination created during the run must win.
      synchronized (this) {
        Files.move(stage, output);
      }
      return names;
    } finally {
      discard(stage, names);
      try {
        Runtime.getRuntime().removeShutdownHook(cleanup);
      } catch (IllegalStateException ignored) {
        // The JVM is already shutting down
      }
    }
  }

  /**
   * Deletes the staged files unless they are published. Writing and publishing hold the same lock,
   * so an interrupted run can neither publish a partial batch nor write after the deletion.
   */
  private synchronized void discard(Path stage, List<String> names) {
    if (Files.notExists(stage)) {
      return;
    }
    try {
      for (var name : names) {
        Files.deleteIfExists(stage.resolve(name));
      }
      Files.delete(stage);
    } catch (IOException e) {
      // Thrown from here, it would replace the error that stopped the batch
      progress.warning(Problem.of(stage.toString(), "cannot delete: " + Exceptions.reason(e)));
    }
  }

  /** Copies only the content, so that the copy gets the same permissions as the other files. */
  private synchronized void copyBase(Path base, Path copy) throws SourceException {
    try (var out = Files.newOutputStream(copy)) {
      Files.copy(base, out);
    } catch (IOException e) {
      throw new SourceException(
          Problem.of(base.toString(), "cannot copy to the output: " + Exceptions.reason(e)), e);
    }
  }

  private CimDatasetGraph read(Path file, boolean full) throws SourceException {
    final var start = System.nanoTime();
    var model = parse(file);
    var data = model.dataset();
    if (full ? !data.isFullModel() : !data.isDifferenceModel()) {
      throw new SourceException(
          Problem.of(
              file.toString(), full ? "expected a FullModel" : "expected a DifferenceModel"));
    }
    var id = data.getModelHeader().getModel();
    if (!ids.add(id)) {
      throw new SourceException(Problem.of(file.toString(), "duplicate model ID " + id));
    }
    if (model.profiles().isEmpty()) {
      throw new SourceException(
          Problem.of(
              file.toString(),
              "no RDFS profile matches md:Model.profile " + model.headerProfiles()));
    }
    if (!parser.getCimProfileRegistry().containsHeaderProfile(model.cimNamespace())) {
      throw new SourceException(
          Problem.of(file.toString(), "no file header profile for " + model.cimNamespace()));
    }
    progress.modelParsed(ids.size(), model, Duration.ofNanos(System.nanoTime() - start));
    return data;
  }

  private ParsedModel parse(Path file) throws SourceException {
    try {
      return reader.read(FileTreeSourceIterator.file(file));
    } catch (RuntimeException e) {
      var outOfMemory = Exceptions.findCause(e, OutOfMemoryError.class);
      if (outOfMemory.isPresent()) {
        throw outOfMemory.get();
      }
      // For example invalid UTF-8, which the XML parser reports without the file
      throw new SourceException(Problem.of(file.toString(), "cannot read: " + e.getMessage()), e);
    }
  }

  private void convertOne(CimDatasetGraph base, Path basePath, Path input, Path file)
      throws SourceException {
    var model = read(input, create);
    var baseId = base.getModelHeader().getModel();
    CimDatasetGraph result;
    try {
      result = create ? converter.difference(base, model) : converter.apply(base, model);
    } catch (RuntimeException e) {
      var reason = String.valueOf(e.getMessage());
      // The converter starts its message with the ID of the faulty model
      if (reason.startsWith("Model " + baseId + ":")) {
        throw new SourceException(Problem.of(basePath.toString(), reason), e);
      }
      var action = create ? "cannot compare with " : "cannot apply to ";
      throw new SourceException(Problem.of(input.toString(), action + basePath + ": " + reason), e);
    }
    if (create) {
      var replaced =
          model.getModelHeader().getSupersedes().stream()
              .filter(id -> !baseId.equals(id))
              .map(Node::toString)
              .sorted()
              .collect(Collectors.joining(", "));
      if (!replaced.isEmpty()) {
        progress.warning(
            Problem.of(
                input.toString(), "replacing Model.Supersedes " + replaced + " with " + baseId));
      }
    }
    write(result, input, file);
  }

  private synchronized void write(CimDatasetGraph model, Path input, Path file)
      throws SourceException {
    try {
      new CimXmlWriter()
          .writeRdfIdAwareCimModel(file, model, false, parser.getCimProfileRegistry());
    } catch (IOException | RuntimeException e) {
      // The writer wraps I/O errors such as a full disk without keeping them as cause
      var reason = e instanceof IOException io ? Exceptions.reason(io) : e.getMessage();
      throw new SourceException(
          Problem.of(input.toString(), "cannot write " + file.getFileName() + ": " + reason), e);
    }
  }

  private String outputName(String name) {
    var stem = name.substring(0, name.length() - 4);
    var extension = name.substring(stem.length());
    if (create) {
      var eq = stem.replaceFirst("(?i)(_EQ)(_\\d+)$", "$1DIFF$2");
      return stem.equals(eq) ? stem + ".diff" + extension : eq + extension;
    }
    if (stem.toLowerCase(Locale.ROOT).endsWith(".diff")) {
      return stem.substring(0, stem.length() - 5) + extension;
    }
    var eq = stem.replaceFirst("(?i)(_EQ)DIFF(_\\d+)$", "$1$2");
    return stem.equals(eq) ? stem + ".full" + extension : eq + extension;
  }
}
