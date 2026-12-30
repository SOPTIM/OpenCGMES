# CIMXML command-line tools

`cimxml2diff` compares each full model against the first and copies that base into a new
directory. `cimxml2full` restores one full file per difference. Both require a new output directory.

```bash
bin/cimxml2diff -s rdfs/ -o send/ base.xml morning.xml evening.xml
bin/cimxml2full -s rdfs/ -o restored/ send/base.xml send/evening.diff.xml
```

The restored `evening.xml` links to `base.xml` by model ID. Original predecessor links are
replaced. See [Difference commands](https://opencgmes.soptim.de/cimxml-cli/differences).

## cimxml2jsonld

Converts the CIMXML files of one CGMES IGM, together with the RDFS profiles they reference, into a
single JSON-LD dataset with the named graphs `cgmes:schema:<keyword>`, `cgmes:header:<keyword>` and
`cgmes:model:<keyword>`, which can be queried with SPARQL.

```bash
bin/cimxml2jsonld --schema rdfs/ --model igm/ --output igm.jsonld.gz
```

Requires Java 21 or newer; without Java, use the Docker image `ghcr.io/soptim/cimxml-cli`.

📖 **Documentation: <https://opencgmes.soptim.de/cimxml-cli/overview>**: options, memory, Docker,
input rules and how to fix rejected input.

## Build

```bash
mvn -pl cimxml-cli -am package
# target/cimxml-cli-<version>.zip  distribution with start scripts
# target/cimxml-cli-<version>.jar  fat JAR
```

The integration tests use official ENTSO-E data from git submodules and are skipped unless they are
initialized: `git submodule update --init --recursive`.
