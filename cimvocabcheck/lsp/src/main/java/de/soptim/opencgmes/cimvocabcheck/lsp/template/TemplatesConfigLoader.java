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

package de.soptim.opencgmes.cimvocabcheck.lsp.template;

import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.soptim.opencgmes.cimvocabcheck.core.config.ConfigLoader;
import de.soptim.opencgmes.cimvocabcheck.core.config.TemplatesConfig;
import de.soptim.opencgmes.cimvocabcheck.core.template.QueryTemplates;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Resolves the {@link QueryTemplates} that apply to a document: the {@code "templates"} block of
 * the {@code "cimvocabcheck"} section in the nearest {@code opencgmes.jsonc}, with its root
 * resolved against the config file's folder. Shared by validation and notebook execution, so a
 * query is checked exactly as it runs.
 *
 * <p>Without a {@code "templates"} block, includes still resolve against the config file's folder
 * (and, with no config file at all, against the document's own folder), but no graph placeholder is
 * mapped and template fragments are not validated on their own.
 *
 * <p>Like {@code NotebookConfigLoader}, reads are forgiving — an unreadable or malformed block is
 * logged and ignored, the validator already reports config syntax problems — and parsed blocks are
 * cached per config file until its modification time or size changes, because this runs on every
 * validation of a templated document.
 */
public final class TemplatesConfigLoader {

  private static final Logger LOG = LoggerFactory.getLogger(TemplatesConfigLoader.class);

  private static final String SECTION = "cimvocabcheck";
  private static final String BLOCK = "templates";

  private static final ObjectMapper MAPPER =
      new ObjectMapper()
          .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
          .configure(JsonReadFeature.ALLOW_JAVA_COMMENTS.mappedFeature(), true)
          .configure(JsonReadFeature.ALLOW_TRAILING_COMMA.mappedFeature(), true);

  /** A cached parse: the file's attributes at parse time, used to detect staleness on access. */
  private record Cached(FileTime mtime, long size, TemplatesConfig config) {}

  private static final Map<Path, Cached> CACHE = new ConcurrentHashMap<>();

  private TemplatesConfigLoader() {}

  /**
   * The templates for documents in {@code dir}; without a folder ({@code null}, an unsaved
   * document) includes cannot be resolved.
   */
  public static QueryTemplates forDirectory(Path dir) {
    if (dir == null) {
      return new QueryTemplates(null, Map.of(), false);
    }
    Optional<Path> configFile = ConfigLoader.discoverFile(dir);
    if (configFile.isEmpty()) {
      return new QueryTemplates(dir.toAbsolutePath().normalize(), Map.of(), false);
    }
    Path configDir = configFile.get().toAbsolutePath().getParent();
    TemplatesConfig config = load(configFile.get());
    try {
      return QueryTemplates.fromConfig(config, configDir);
    } catch (InvalidPathException e) {
      LOG.warn("Ignoring invalid templates root in {}: {}", configFile.get(), e.getMessage());
      return QueryTemplates.fromConfig(null, configDir);
    }
  }

  /** The config file's {@code "templates"} block, or {@code null} when it has none. */
  private static TemplatesConfig load(Path configFile) {
    BasicFileAttributes attrs;
    try {
      attrs = Files.readAttributes(configFile, BasicFileAttributes.class);
    } catch (IOException e) {
      CACHE.remove(configFile);
      return null;
    }
    Cached cached = CACHE.get(configFile);
    if (cached != null
        && cached.mtime().equals(attrs.lastModifiedTime())
        && cached.size() == attrs.size()) {
      return cached.config();
    }
    TemplatesConfig config = parse(configFile);
    CACHE.put(configFile, new Cached(attrs.lastModifiedTime(), attrs.size(), config));
    return config;
  }

  private static TemplatesConfig parse(Path configFile) {
    try {
      JsonNode root = MAPPER.readTree(configFile.toFile());
      JsonNode section = root == null ? null : root.get(SECTION);
      JsonNode block = section == null ? null : section.get(BLOCK);
      if (block == null || block.isNull()) {
        return null;
      }
      return MAPPER.treeToValue(block, TemplatesConfig.class);
    } catch (IOException | RuntimeException e) {
      LOG.warn("Ignoring unreadable templates block in {}: {}", configFile, e.getMessage());
      return null;
    }
  }
}
