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

package de.soptim.opencgmes.cimreader.core;

import static de.soptim.opencgmes.cimreader.core.TestModelBuilder.fullModel;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import de.soptim.opencgmes.cimreader.core.source.XmlSource;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.Test;

public class CimHeaderReaderTest {

  private final CimHeaderReader reader = new CimHeaderReader();

  @Test
  public void emptyList_returnsEmptyList() throws IOException {
    assertTrue(reader.readHeaders(List.of()).isEmpty());
  }

  @Test
  public void readsHeadersInSourceOrder() throws IOException {
    var s1 = fullModel("urn:uuid:f1").version("3").toXmlSource();
    var s2 = fullModel("urn:uuid:f2").toXmlSource();

    var result = reader.readHeaders(List.of(s1, s2));

    assertEquals(2, result.size());
    assertSame(s1, result.get(0).xmlSource());
    assertSame(s2, result.get(1).xmlSource());
    assertEquals("urn:uuid:f1", result.get(0).header().getModel().getURI());
    assertEquals("3", result.get(0).header().getVersion().getLiteralLexicalForm());
    assertEquals("urn:uuid:f2", result.get(1).header().getModel().getURI());
  }

  @Test
  public void closesOpenedStreams() throws IOException {
    var source = new ClosingTrackingSource(fullModel("urn:uuid:f1").toXml());

    reader.readHeaders(List.of(source));

    assertTrue(source.closed);
  }

  @Test
  public void failingSources_areCollectedIntoOneException() {
    var ok = fullModel("urn:uuid:f1").toXmlSource();
    var bad1 = new FailingSource("bad1");
    var bad2 = new FailingSource("bad2");

    var e = assertThrows(IOException.class,
        () -> reader.readHeaders(List.of(bad1, ok, bad2)));

    assertEquals("Failed to read 2 of 3 headers", e.getMessage());
    assertEquals(2, e.getSuppressed().length);
    assertTrue(e.getSuppressed()[0].getMessage().contains("bad1"));
    assertTrue(e.getSuppressed()[1].getMessage().contains("bad2"));
    assertEquals("boom bad1", e.getSuppressed()[0].getCause().getMessage());
  }

  private record FailingSource(String name) implements XmlSource {

    @Override
    public InputStream open() throws IOException {
      throw new IOException("boom " + name);
    }

    @Override
    public String toString() {
      return name;
    }
  }

  private static final class ClosingTrackingSource implements XmlSource {

    private final byte[] content;
    private boolean closed;

    ClosingTrackingSource(String xml) {
      content = xml.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public InputStream open() {
      return new ByteArrayInputStream(content) {
        @Override
        public void close() throws IOException {
          closed = true;
          super.close();
        }
      };
    }
  }
}