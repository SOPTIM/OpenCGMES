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

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import de.soptim.opencgmes.cimxml.parser.CimXmlParser;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import org.apache.jena.riot.system.ErrorHandlerFactory;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class DifferenceCommandTest {
  private static final String DIFF = "cimxml2diff";
  private static final String FULL = "cimxml2full";
  private static final String FIRST = "urn:uuid:b3a2caf9-c2e8-56c9-82e5-bccce87d409b";
  private static final String SECOND = "urn:uuid:a20bb7bc-ee21-4db4-b4b2-237383dd8888";
  private static final String THIRD = "urn:uuid:30fca31a-aa06-4480-ba33-ddb09add1ba8";
  @Rule public TemporaryFolder tmp = new TemporaryFolder();
  private final StringWriter err = new StringWriter();
  private final StringWriter out = new StringWriter();
  private Path schema;
  private Path base;
  private Path second;
  private Path third;
  private Path send;
  private Path restored;

  @Before
  public void setUp() throws IOException {
    schema = TestData.copyMiniRdfs(tmp.newFolder("schema").toPath());
    var dir = TestData.copyMiniModels(tmp.newFolder("my inputs").toPath());
    base = dir.resolve("MINI_EQ.xml");
    second = dir.resolve("area_EQ_002.xml");
    third = dir.resolve("revision 3.xml");
    var xml = Files.readString(base);
    TestData.write(second, xml.replace(FIRST, SECOND).replace("Line 1", "Line A"));
    TestData.write(
        third,
        xml.replace(FIRST, THIRD)
            .replace("Line 1", "Line B")
            .replace(
                "</md:FullModel>",
                "<md:Model.Supersedes rdf:resource=\"" + SECOND + "\"/></md:FullModel>"));
    send = tmp.getRoot().toPath().resolve("send");
    restored = tmp.getRoot().toPath().resolve("restored");
  }

  private int run(String name, String... args) {
    err.getBuffer().setLength(0);
    out.getBuffer().setLength(0);
    return DifferenceCommand.commandLine(name)
        .setErr(new PrintWriter(err, true))
        .setOut(new PrintWriter(out, true))
        .execute(args);
  }

  private void convert(int expected, String name, Path output, Path... inputs) {
    var args = new ArrayList<>(List.of("-s", schema.toString(), "-o", output.toString()));
    for (var path : inputs) {
      args.add(path.toString());
    }
    int status = run(name, args.toArray(String[]::new));
    assertEquals(err.toString(), expected, status);
    assertEquals("", out.toString());
  }

  @Test
  public void commandNamesAndUsage() {
    for (var command : List.of(DIFF, FULL)) {
      assertEquals(0, run(command, "--help"));
      assertTrue(out.toString(), out.toString().startsWith("Usage: " + command));
      assertEquals(0, run(command, "--version"));
      assertTrue(out.toString(), out.toString().startsWith(command + " "));
      convert(2, command, send, base);
      assertEquals(
          2,
          run(
              command,
              "-s",
              schema.toString(),
              "-o",
              send.toString(),
              "-q",
              "-v",
              base.toString(),
              second.toString()));
      assertTrue(err.toString().contains("cannot be combined"));
    }
  }

  @Test
  public void mainSelectsCommandByFirstArgument() throws Exception {
    assertEquals(DIFF, versionedName(DIFF, "--version"));
    assertEquals(FULL, versionedName(FULL, "--version"));
    assertEquals("cimxml2jsonld", versionedName("--version"));
  }

  private String versionedName(String... args) throws Exception {
    var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
    var classPath = System.getProperty("java.class.path");
    var line = new ArrayList<>(List.of(java, "-cp", classPath, Main.class.getName()));
    line.addAll(List.of(args));
    var log = tmp.newFile().toPath();
    var process =
        new ProcessBuilder(line).redirectErrorStream(true).redirectOutput(log.toFile()).start();
    int status = process.waitFor();
    var printed = Files.readString(log);
    assertEquals(printed, 0, status);
    return printed.split(" ", 2)[0];
  }

  @Test
  public void outputNamesLeadBackToTheOriginal() throws IOException {
    var upper = Files.move(third, third.resolveSibling("Revision 3.XML"));
    var lower = Files.move(second, second.resolveSibling("area_eq_002.xml"));
    convert(0, DIFF, send, base, upper, lower);
    var external = send.resolve("external.xml");
    Files.move(send.resolve("Revision 3.diff.XML"), external);
    convert(0, FULL, restored, base, external, send.resolve("area_eqDIFF_002.xml"));
    assertTrue(Files.exists(restored.resolve("external.full.xml")));
    assertTrue(Files.exists(restored.resolve("area_eq_002.xml")));
    Files.move(external, send.resolve("Revision 3.diff.XML"));
    var again = restored.resolveSibling("again");
    convert(0, FULL, again, base, send.resolve("Revision 3.diff.XML"));
    assertTrue(Files.exists(again.resolve("Revision 3.XML")));
  }

  @Test
  public void namesTheFaultyFile() throws IOException {
    var xml = Files.readString(second).replace("Line A", "Straße");
    TestData.write(second, xml.getBytes(StandardCharsets.ISO_8859_1));
    convert(1, DIFF, send, base, third, second);
    assertTrue(err.toString(), err.toString().contains(second + ": cannot read: Invalid UTF-8"));

    var twoTypes = "<cim:Bay rdf:about=\"#_26d998ba-5218-5f6c-be6f-bd3aaaa4de61\"/></rdf:RDF>";
    TestData.write(base, Files.readString(base).replace("</rdf:RDF>", twoTypes));
    convert(1, DIFF, send, base, third);
    assertTrue(err.toString(), err.toString().contains("nothing was written: " + base + ": Model"));
  }

  @Test
  public void restoresBothTargetsIndependentlyAndReportsReplacedLink() throws IOException {
    convert(0, DIFF, send, base, second, third);
    assertTrue(
        err.toString(),
        err.toString()
            .contains(third + ": replacing Model.Supersedes " + SECOND + " with " + FIRST));
    assertEquals(
        1, err.toString().lines().filter(s -> s.contains("replacing Model.Supersedes")).count());
    var copy = send.resolve(base.getFileName());
    assertArrayEquals(Files.readAllBytes(base), Files.readAllBytes(copy));
    convert(
        0,
        FULL,
        restored,
        copy,
        send.resolve("revision 3.diff.xml"),
        send.resolve("area_EQDIFF_002.xml"));
    assertFalse(Files.exists(restored.resolve(base.getFileName())));
    var parser = new CimXmlParser(ErrorHandlerFactory.errorHandlerNoWarnings);
    for (var file : List.of(second, third)) {
      var source = parser.parseCimModel(file);
      var result = parser.parseCimModel(restored.resolve(file.getFileName()));
      assertTrue(source.getBody().isIsomorphicWith(result.getBody()));
      assertEquals(source.getModelHeader().getModel(), result.getModelHeader().getModel());
      assertEquals(FIRST, result.getModelHeader().getSupersedes().iterator().next().getURI());
    }
  }

  @Test
  public void publishedOutputUsesNormalPermissions() throws IOException {
    var sibling = Files.createDirectory(send.resolveSibling("ordinary"));
    Assume.assumeTrue(Files.getFileAttributeView(sibling, PosixFileAttributeView.class) != null);
    Files.setPosixFilePermissions(base, PosixFilePermissions.fromString("r--------"));
    convert(0, DIFF, send, base, second);
    convert(0, FULL, restored, base, send.resolve("area_EQDIFF_002.xml"));
    var expected = Files.getPosixFilePermissions(sibling);
    assertEquals(expected, Files.getPosixFilePermissions(send));
    assertEquals(expected, Files.getPosixFilePermissions(restored));
    assertEquals(
        Files.getPosixFilePermissions(send.resolve("area_EQDIFF_002.xml")),
        Files.getPosixFilePermissions(send.resolve(base.getFileName())));
  }

  @Test
  public void invalidLastFileLeavesNoOutputOrStagingDirectory() throws IOException {
    TestData.write(third, "<not-xml");
    convert(1, DIFF, send, base, second, third);
    assertTrue(err.toString(), err.toString().contains(third.toString()));
    assertTrue(err.toString().contains("nothing was written"));
    assertFalse(err.toString().contains("Done:"));
    assertFalse(Files.exists(send));
    try (var files = Files.list(send.getParent())) {
      assertFalse(files.anyMatch(p -> p.getFileName().toString().startsWith(".cimxml-")));
    }
  }

  @Test
  public void refusesExistingFileAndDirectory() throws IOException {
    TestData.write(send, "keep me");
    convert(2, DIFF, send, base, second);
    assertTrue(err.toString().contains("already exists"));
    assertEquals("keep me", Files.readString(send));
    TestData.write(restored.resolve("revision 3.xml"), "existing");
    convert(2, FULL, restored, base, third);
    assertEquals("existing", Files.readString(restored.resolve("revision 3.xml")));
  }

  @Test
  public void rejectsDuplicateNamesAndIds() throws IOException {
    var duplicate = tmp.newFolder("other").toPath().resolve(second.getFileName());
    Files.copy(third, duplicate);
    convert(1, DIFF, send, base, second, duplicate);
    assertTrue(err.toString().contains("duplicate output name"));
    convert(1, DIFF, send, base, third, duplicate);
    assertTrue(err.toString().contains("duplicate model ID"));
    assertFalse(Files.exists(send));
  }

  @Test
  public void rejectsWrongBaseOrWrongKindOfFile() {
    convert(0, DIFF, send, base, third);
    var diff = send.resolve("revision 3.diff.xml");
    convert(1, FULL, restored, second, diff);
    assertTrue(err.toString(), err.toString().contains(diff.toString()));
    assertTrue(err.toString().contains("Supersedes"));
    convert(1, FULL, restored, base, second);
    assertTrue(err.toString().contains("expected a DifferenceModel"));
    convert(1, DIFF, restored, diff, second);
    assertTrue(err.toString().contains("expected a FullModel"));
    assertFalse(Files.exists(restored));
  }

  @Test
  public void missingProfilesAndInputsIdentifySource() throws IOException {
    convert(1, DIFF, send, base, third.resolveSibling("missing.xml"));
    assertTrue(err.toString(), err.toString().contains("missing.xml"));
    Files.delete(schema.resolve("FileHeader.rdf"));
    convert(1, DIFF, send, base, second);
    assertTrue(err.toString().contains("no file header profile"));
    assertTrue(err.toString().contains(base.toString()));
    assertFalse(Files.exists(send));
  }
}
