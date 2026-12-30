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

import de.soptim.opencgmes.cimxmlcli.output.OutputTarget;
import de.soptim.opencgmes.cimxmlcli.progress.ConsoleProgressReporter;
import de.soptim.opencgmes.cimxmlcli.progress.Verbosity;
import de.soptim.opencgmes.cimxmlcli.source.SourceException;
import de.soptim.opencgmes.cimxmlcli.util.Exceptions;
import de.soptim.opencgmes.cimxmlcli.validation.ConversionException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.ExitCode;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParameterException;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.Spec;

/** Shared options and diagnostics for the two fixed-base conversions. */
@Command(
    mixinStandardHelpOptions = true,
    versionProvider = VersionProvider.class,
    sortOptions = false,
    usageHelpAutoWidth = true,
    exitCodeListHeading = "%nExit codes:%n",
    exitCodeList = {"0:all files written", "1:conversion failed", "2:usage error"})
final class DifferenceCommand implements Callable<Integer> {
  @Spec private CommandSpec spec;

  @Option(
      names = {"-s", "--schema"},
      required = true,
      paramLabel = "<dir>",
      description =
          "Folder with header and model RDFS profiles (searched recursively, ZIPs included).")
  private Path schema;

  @Option(
      names = {"-o", "--output"},
      required = true,
      paramLabel = "<dir>",
      description = "New output directory. Created only if every file succeeds.")
  private Path output;

  @Parameters(index = "0", paramLabel = "<base.xml>", description = "Common full model.")
  private Path base;

  @Parameters(
      index = "1..*",
      arity = "1..*",
      paramLabel = "<model.xml>",
      description = "One or more individual CIMXML files. Order does not matter.")
  private List<Path> models;

  @Option(
      names = {"-q", "--quiet"},
      description = "Only print errors. Hides warnings about replaced predecessor links.")
  private boolean quiet;

  @Option(
      names = {"-v", "--verbose"},
      description = "Also print individual parser warnings and stack traces.")
  private boolean verbose;

  private final boolean create;

  private DifferenceCommand(boolean create) {
    this.create = create;
  }

  static CommandLine commandLine(String name) {
    boolean create = name.equals("cimxml2diff");
    var cmd = new CommandLine(new DifferenceCommand(create)).setCommandName(name);
    cmd.getCommandSpec()
        .usageMessage()
        .description(
            create
                ? "Copy the base and compare each full model against it. Original predecessor links"
                    + " are replaced."
                : "Restore one full model per difference. Each must link directly to the given"
                    + " base.");
    return cmd;
  }

  @Override
  public Integer call() {
    validateOptions();
    var verbosity = quiet ? Verbosity.QUIET : verbose ? Verbosity.VERBOSE : Verbosity.NORMAL;
    Cimxml2JsonLdCommand.configureLogging(verbosity);
    var err = spec.commandLine().getErr();
    var progress = new ConsoleProgressReporter(err, verbosity);
    String failure = spec.name() + ": nothing was written: ";
    try {
      var batch = new DifferenceBatch(create, progress);
      var files = batch.convert(schema, base, models, output);
      if (!quiet) {
        for (var file : files) {
          err.println("Done: " + output.resolve(file));
        }
      }
      return ExitCode.OK;
    } catch (ConversionException e) {
      err.println(failure + e.getMessage());
      e.getProblems().forEach(p -> err.println("  " + p.format()));
    } catch (SourceException | IOException | RuntimeException e) {
      err.println(
          failure + (e instanceof IOException io ? Exceptions.describe(io) : e.getMessage()));
      if (verbose) {
        e.printStackTrace(err);
      }
    } catch (OutOfMemoryError e) {
      err.println(failure + "not enough memory; increase JAVA_OPTS, e.g. JAVA_OPTS=-Xmx8g");
    }
    return ExitCode.SOFTWARE;
  }

  private void validateOptions() {
    if (quiet && verbose) {
      throw usage("--quiet and --verbose cannot be combined.");
    }
    if (!Files.isDirectory(schema)) {
      throw usage("--schema: '" + schema + "' is not an existing directory.");
    }
    if (Files.exists(output, LinkOption.NOFOLLOW_LINKS)) {
      throw usage("--output: '" + output + "' already exists. Choose a new directory.");
    }
    try {
      OutputTarget.checkWritable(output);
    } catch (IllegalArgumentException e) {
      throw usage("--output: " + e.getMessage() + ".");
    }
    requireXml(base);
    models.forEach(this::requireXml);
  }

  private void requireXml(Path path) {
    if (!path.toString().toLowerCase(Locale.ROOT).endsWith(".xml")) {
      throw usage("'" + path + "' must be an individual .xml file.");
    }
  }

  private ParameterException usage(String message) {
    return new ParameterException(spec.commandLine(), message);
  }
}
