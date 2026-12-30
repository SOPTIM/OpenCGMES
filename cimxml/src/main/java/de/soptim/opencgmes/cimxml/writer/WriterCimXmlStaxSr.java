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

package de.soptim.opencgmes.cimxml.writer;

import de.soptim.opencgmes.cimxml.rdfs.CimProfileRegistry;
import de.soptim.opencgmes.cimxml.sparql.core.CimDatasetGraph;
import java.io.OutputStream;
import java.io.Writer;
import javax.xml.stream.XMLOutputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamWriter;
import org.apache.jena.riot.RiotException;
import org.apache.jena.riot.system.ErrorHandler;
import org.apache.jena.riot.system.ErrorHandlerFactory;
import org.apache.jena.riot.system.PrefixMap;
import org.codehaus.stax2.XMLStreamWriter2;

/**
 * IEC 61970-552 CIMXML writer for OpenCGMES.
 *
 * <p>This writer creates a Common Information Model (CIM) XML file for a {@link CimDatasetGraph}
 * and writes it into a {@link Writer} or an {@link OutputStream}. It handles special features
 * unique to CIMXML such as:
 *
 * <ul>
 *   <li>Shortening canonical UUIDs in the body and preserving full header references</li>
 *   <li>Removing datatype information from the output file</li>
 *   <li>Support for FullModel and DifferenceModel structures</li>
 * </ul>
 * This implementation uses StAX via {@link XMLStreamWriter}.
 *
 * <p>Optionally, the output may also be sorted.
 *
 * @see <a href="https://webstore.iec.ch/en/publication/25939">https://webstore.iec.ch/en/publication/25939</a>
 */
public class WriterCimXmlStaxSr {

  /**
   * Creates the {@link XMLOutputFactory} that provides the XMLStreamWriter used for serialization.
   * This is {@link com.fasterxml.aalto.stax.OutputFactoryImpl}, configured for speed.
   *
   * @return the {@link XMLOutputFactory} that provides the XMLStreamWriter used for serialization
   */
  public static XMLOutputFactory createXmlOutputFactory() {
    var factory = new com.fasterxml.aalto.stax.OutputFactoryImpl();
    factory.configureForSpeed();
    return factory;
  }

  private static final XMLOutputFactory xmlOutputFactory = createXmlOutputFactory();

  private final ErrorHandler errorHandler;

  /**
   * Creates a new WriterCimXmlStaxSr with the default error handler.
   */
  public WriterCimXmlStaxSr() {
    this(ErrorHandlerFactory.errorHandlerStd);
  }

  /**
   * Creates a new WriterCimXmlStaxSr with the given error handler.
   *
   * @param errorHandler the error handler used when writing
   */
  public WriterCimXmlStaxSr(ErrorHandler errorHandler) {
    this.errorHandler = errorHandler;
  }

  /**
   * Writes CIMXML for the given CIM Dataset Graph to the given OutputStream.
   *
   * @param out             the OutputStream receiving the CIMXML
   * @param cimDatasetGraph the input CIM Dataset Graph
   */
  public void write(OutputStream out, CimDatasetGraph cimDatasetGraph) {
    write(out, cimDatasetGraph, null, false);
  }

  /**
   * Writes CIMXML for the given CIM Dataset Graph to the given OutputStream.
   *
   * @param out             the OutputStream receiving the CIMXML
   * @param cimDatasetGraph the input CIM Dataset Graph
   * @param prefixMap       the prefixMap to be used in the CIMXML - uses prefixes from the CIM
   *                        Dataset Graph if null
   * @param sorted          whether the resulting CIMXML should be sorted. This may impact
   *                        performance
   */
  public void write(OutputStream out, CimDatasetGraph cimDatasetGraph, PrefixMap prefixMap,
      boolean sorted) {
    write(out, cimDatasetGraph, prefixMap, sorted, null);
  }

  /**
   * Writes CIMXML for the given CIM Dataset Graph to the given OutputStream.
   *
   * @param out                the OutputStream receiving the CIMXML
   * @param cimDatasetGraph    the input CIM Dataset Graph
   * @param prefixMap          the prefixMap to be used in the CIMXML - uses prefixes from the CIM
   *                           Dataset Graph if null
   * @param sorted             whether the resulting CIMXML should be sorted. This may impact
   *                           performance
   * @param cimProfileRegistry a CimProfileRegistry used to determine whether to use rdf:ID or
   *                           rdf:about for subjects, may be null
   */
  public void write(OutputStream out, CimDatasetGraph cimDatasetGraph, PrefixMap prefixMap,
      boolean sorted, CimProfileRegistry cimProfileRegistry) {
    try {
      var xmlStreamWriter = new IndentingXmlStreamWriter(
          (XMLStreamWriter2) xmlOutputFactory.createXMLStreamWriter(out));
      serialize(xmlStreamWriter, cimDatasetGraph, prefixMap, sorted, cimProfileRegistry);
      xmlStreamWriter.close();
    } catch (XMLStreamException ex) {
      throw new RiotException("Failed to create the XMLStreamWriter", ex);
    }
  }

  /**
   * Writes CIMXML for the given CIM Dataset Graph to the given Writer.
   *
   * @param out             the Writer receiving the CIMXML
   * @param cimDatasetGraph the input CIM Dataset Graph
   */
  public void write(Writer out, CimDatasetGraph cimDatasetGraph) {
    write(out, cimDatasetGraph, null, false);
  }

  /**
   * Writes CIMXML for the given CIM Dataset Graph to the given Writer.
   *
   * @param out             the Writer receiving the CIMXML
   * @param cimDatasetGraph the input CIM Dataset Graph
   * @param prefixMap       the prefixMap to be used in the CIMXML - uses prefixes from the CIM
   *                        Dataset Graph if null
   * @param sorted          whether the resulting CIMXML should be sorted. This may impact
   *                        performance
   */
  public void write(Writer out, CimDatasetGraph cimDatasetGraph, PrefixMap prefixMap,
      boolean sorted) {
    write(out, cimDatasetGraph, prefixMap, sorted, null);
  }

  /**
   * Writes CIMXML for the given CIM Dataset Graph to the given Writer.
   *
   * @param out                the Writer receiving the CIMXML
   * @param cimDatasetGraph    the input CIM Dataset Graph
   * @param prefixMap          the prefixMap to be used in the CIMXML - uses prefixes from the CIM
   *                           Dataset Graph if null
   * @param sorted             whether the resulting CIMXML should be sorted. This may impact
   *                           performance
   * @param cimProfileRegistry a CimProfileRegistry used to determine whether to use rdf:ID or
   *                           rdf:about for subjects, may be null
   */
  public void write(Writer out, CimDatasetGraph cimDatasetGraph, PrefixMap prefixMap,
      boolean sorted, CimProfileRegistry cimProfileRegistry) {
    try {
      var xmlStreamWriter = new IndentingXmlStreamWriter(
          (XMLStreamWriter2) xmlOutputFactory.createXMLStreamWriter(out));
      serialize(xmlStreamWriter, cimDatasetGraph, prefixMap, sorted, cimProfileRegistry);
      xmlStreamWriter.close();
    } catch (XMLStreamException ex) {
      throw new RiotException("Failed to create the XMLStreamWriter", ex);
    }
  }

  private void serialize(XMLStreamWriter xmlStreamWriter, CimDatasetGraph cimDatasetGraph,
      PrefixMap prefixMap, boolean sorted, CimProfileRegistry cimProfileRegistry) {
    var serializer = new SerializerCimXmlStaxSr(
        xmlStreamWriter,
        cimDatasetGraph,
        prefixMap,
        sorted,
        errorHandler,
        cimProfileRegistry);
    try {
      serializer.serialize();
    } catch (Exception e) {
      throw new RiotException(e);
    }
  }
}
