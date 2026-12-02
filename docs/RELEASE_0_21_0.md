# TruffleData 0.21.0

Maven and Gradle applications can use the experimental KDL 2 reader by adding
`dev.elide:truffledata-kdl:0.21.0`. The TruffleData BOM manages the version. The jar
includes its parser and runs on Java 25 and GraalVM Native Image.

Select a path of node names, bind positional arguments and named properties to a schema,
and read the results as owned rows. The parser accepts UTF-8 byte arrays and streams.
Applications can reuse a parsed document across plans and can initialize reusable
plans at image build time. [Maven coordinates and examples](https://github.com/elide-dev/truffledata/blob/v0.21.0/docs/STATIC_PLANS.md#kdl)
