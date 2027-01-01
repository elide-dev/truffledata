#!/usr/bin/env python3
"""Summarize coverage gaps and enforce complete method coverage of core access surfaces."""
import json
from pathlib import Path
import sys

CORE_ACCESS_CLASSES = {
    'AbstractRow', 'DataArray', 'DataGraph', 'ExactNumber', 'Missing', 'OwnedArray', 'PayloadBudget',
}

TRUFFLE_ACCESS_CLASSES = {
    'DataLibrary', 'DynamicRecord', 'ReadBooleanNode', 'ReadDoubleNode', 'ReadLengthNode', 'ReadLongNode',
    # Layout-bound accessors (protobuf performance plan Task B2): AccessorTest and
    # TypedAcceptance.accessors run every method against the uncached DataLibrary.
    'Accessor', 'LibraryAccessor',
}


ACCESS_SOURCES = (
    {f'core/src/main/java/dev/elide/truffledata/{name}.java' for name in CORE_ACCESS_CLASSES}
    | {f'truffle/src/main/java/dev/elide/truffledata/{name}.java' for name in TRUFFLE_ACCESS_CLASSES}
    | {
        f'truffle/src/main/java/dev/elide/truffledata/tape/{name}.java'
        for name in ('TapeExportNode', 'TruffleSink', 'TypedAccess', 'TypedGuest')
    }
    | {
    'truffle/src/main/java/dev/elide/truffledata/truffle/TruffleGraph.java',
    'protobuf-runtime/src/main/java/dev/elide/truffledata/protobuf/ProtoRow.java',
    'protobuf-runtime/src/main/java/dev/elide/truffledata/protobuf/SlabRow.java',
    'protobuf-runtime/src/main/java/dev/elide/truffledata/protobuf/SlabMessage.java',
    'protobuf-runtime/src/main/java/dev/elide/truffledata/protobuf/SlabArray.java',
    'protobuf-runtime/src/main/java/dev/elide/truffledata/protobuf/SlabBytes.java',
    'protobuf-runtime/src/main/java/dev/elide/truffledata/protobuf/ProtoAccess.java',
    'protobuf-runtime/src/main/java/dev/elide/truffledata/protobuf/ProtoCodec.java',
    'protobuf-runtime/src/main/java/dev/elide/truffledata/protobuf/GeneratedMessage.java',
    'protobuf-runtime/src/main/java/dev/elide/truffledata/protobuf/GeneratedInput.java',
    'protobuf-runtime/src/main/java/dev/elide/truffledata/protobuf/GeneratedGraphInput.java',
    'protobuf-runtime/src/main/java/dev/elide/truffledata/protobuf/GeneratedOutput.java',
    'protobuf-buffa/src/main/java/dev/elide/truffledata/buffa/BorrowedBytes.java',
    'protobuf-buffa/src/main/java/dev/elide/truffledata/buffa/BorrowedSlabRow.java',
    'protobuf-buffa/src/main/java/dev/elide/truffledata/buffa/BorrowedSlabMessage.java',
    'protobuf-buffa/src/main/java/dev/elide/truffledata/buffa/BorrowedSlabArray.java',
    'protobuf-buffa/src/main/java/dev/elide/truffledata/buffa/BorrowedMaterializedArray.java',
    'protobuf-buffa/src/main/java/dev/elide/truffledata/buffa/BorrowedMaterializedRow.java',
    'protobuf-buffa/src/main/java/dev/elide/truffledata/buffa/SlabSession.java',
    'protobuf-buffa/src/main/java/dev/elide/truffledata/buffa/WireField.java',
    'protobuf-buffa/src/main/java/dev/elide/truffledata/buffa/WireInput.java',
    'protobuf-buffa/src/main/java/dev/elide/truffledata/buffa/WireMessage.java',
    'protobuf-buffa/src/main/java/dev/elide/truffledata/buffa/ViewOwner.java',
    'protobuf-buffa/src/main/java/dev/elide/truffledata/buffa/TypedRow.java',
    'protobuf-buffa/src/main/java/dev/elide/truffledata/buffa/TypedArray.java',
    'protobuf-buffa/src/main/java/dev/elide/truffledata/buffa/TypedMessage.java',
} | {
    # Every hand-written JSON source (//json and //json:jvm); generated bindings live in //json:bindings.
    # The format-neutral classes moved to //tape (YAML plan Task 4) and are listed below.
    f'json/src/main/java/dev/elide/truffledata/json/{name}.java' for name in (
        'DuplicateKeyPolicy', 'JsonCellsRoute', 'JsonCodec', 'JsonDecoder', 'JsonFormatOptions',
        'JsonArenaTemplate', 'JsonPlanArena',
        'JsonInput', 'JsonInputFeature', 'JsonJvm', 'JsonLimits', 'JsonMessage', 'JsonPlan', 'JsonStaticPlan',
        'JsonReader', 'JsonWriter', 'TapeJsonReader', 'TextJsonReader',
        'JsonSession', 'JsonStream', 'JsonStreamOptions', 'JsonSvm', 'SurrogatePolicy',
        # JvmSessionBackend was missing before Task 4 (test_coverage_contract failed on it).
        'JvmSessionBackend', 'JvmTypedOwner', 'SvmTypedOwner', 'SvmJsonMessage',
    )
} | {
    # Every hand-written shared tape source (//tape and //tape:jvm), run on this lane through the JSON
    # suites: JsonOwner → TapeOwner, JsonValue → TapeValue, JsonSink → TapeSink, JsonText → TapeText,
    # JsonKey → TapeKey, JsonSnapshot → TapeSnapshot, JsonExportNode → TapeExportNode, JsonTextArena →
    # TapeTextArena, JsonBorrow → TapeBorrow, JsonTypedOwner → TypedOwner, JsonRecord → TypedRecord,
    # JsonArray → TypedArray, JsonAccess → TypedAccess, JsonPlan.Layout → TypedLayout,
    # JsonMessage.Lexical → TapeLexical; JavaSink, TruffleSink and the tapes keep their names;
    # TapeSession, TapeStream and TapeFormat hold what JsonSession and JsonStream shared.
    f'tape/src/main/java/dev/elide/truffledata/tape/{name}.java' for name in (
        'HeapTape', 'TapeReader', 'SvmTape', 'SegmentTape', 'AliasExport', 'HeapValueTape', 'JavaSink', 'OwnerStateException', 'TapeBorrow', 'TapeExport',
        'TapeDecimals', 'TapeFormat', 'TapeKey', 'TapeLexical', 'TapeMember', 'TapeOwner', 'TapeSession', 'TapeSink', 'TapeSnapshot',
        'TapeStream', 'TapeText', 'TapeTextArena', 'TapeTypedDecoder', 'TapeValue',
        'TypedArray', 'TypedLayout', 'TypedOwner', 'TypedRecord',
        # Java producers' compact-tape writer (the Java YAML kernel, #41).
        'TapeBuilder',
    )
} | {
    # Native YAML's JVM integration covers the common API; SVM intrinsics are tested in its image.
    f'yaml/src/main/java/dev/elide/truffledata/yaml/{name}.java' for name in (
        'Aliases', 'DuplicateKeys', 'KeyKind', 'Style', 'UnknownTags', 'VersionDirective',
        'Yaml', 'YamlSchema', 'YamlOptions', 'YamlLimits', 'YamlDirectives', 'YamlMetadata',
        'ResultMetadata', 'YamlSession', 'YamlMessage', 'YamlStream', 'YamlStreamOptions',
        'YamlJvm', 'YamlSvm', 'JvmSessionBackend', 'SvmSessionBackend', 'YamlPlan', 'YamlStaticPlan',
        'JvmTypedOwner', 'SvmTypedOwner', 'JvmPlanBackend', 'SvmYamlMessage',
        # Static-archive provider and plan (//yaml:svm, truffledata-yaml-native; #41).
        'SvmPlanBackend', 'SvmSessionProvider', 'YamlSessionProvider', 'YamlStatus',
        # The opt-in Myna cells route's selectors (truffledata.yaml.cells): the JVM holder, the
        # image singleton's interface, its build-time holder and the hosted Feature. The route
        # itself is //yaml/cells.
        'CellsRoute', 'SvmCells', 'SvmRoute', 'YamlFeature',
        # Shared scalar resolution and the emitter (#42).
        'ScalarResolver', 'YamlScalars', 'YamlEmitOptions', 'YamlEmitter', 'YamlWriter',
        # The pure-Java kernel (//yaml:java), differentially tested against native (#41), its
        # parser-neutral event boundary and the SnakeYAML Engine event source (//yaml:snakeyaml).
        'JavaDecoder', 'JavaFailure', 'JavaInput', 'JavaPlanBackend', 'JavaSessionBackend',
        'JavaSessionProvider', 'JavaStream', 'JavaTypedOwner', 'YamlJava',
        'events/YamlEvents', 'events/YamlEventSource', 'events/YamlMark', 'events/YamlScalarStyle',
        'events/YamlSyntaxException', 'snakeyaml/SnakeYamlEventSource',
    )
} | {
    f'arrow/src/main/java/dev/elide/truffledata/arrow/{name}.java' for name in (
        'Arrow', 'ArrowBackend', 'ArrowBatch', 'ArrowBinary', 'ArrowColumn', 'ArrowRow',
        'ArrowVector', 'FfmArrow', 'SvmArrow',
    )
} | {
    f'toml/src/main/java/dev/elide/truffledata/toml/{name}.java' for name in (
        'Toml', 'TomlDocument', 'TomlException', 'TomlWriter', 'FfmToml', 'SvmToml',
    )
} | {
    # Every CSV source: the scanner, ingest and typed conversions run on every read path, and the
    # batch, row and text views are the guest and embedder access surfaces.
    f'csv/src/main/java/dev/elide/truffledata/csv/{name}.java' for name in (
        'BatchBuilder', 'Column', 'CommonsScanner', 'Csv', 'CsvBatch', 'CsvFormat', 'CsvIndexing',
        'CsvKernel', 'CsvLimits', 'CsvMapping', 'CsvPlan', 'CsvReader', 'CsvRow', 'CsvScanner',
        'CsvSink', 'CsvText', 'CsvWriter', 'Dialect', 'IndexScan', 'Nulls', 'Numbers', 'Utf8',
        # The structural index every parse path frames records over, and its built-in kernel.
        'kernel/BlockStep', 'kernel/CsvIndex', 'kernel/CsvIndexer', 'kernel/SwarIndexer',
    )
})

# Interfaces with only abstract methods have an LCOV record but no executable method. Any method
# they gain is enforced like every other access method.
DECLARATION_ONLY_SOURCES = {
    # The cells route's image singleton (//yaml:svm): two abstract methods, implemented by
    # //yaml/cells and reached only in an image built with -Dtruffledata.yaml.cells=true.
    'yaml/src/main/java/dev/elide/truffledata/yaml/SvmCells.java',
    'tape/src/main/java/dev/elide/truffledata/tape/TapeLexical.java',
    'tape/src/main/java/dev/elide/truffledata/tape/TapeSink.java',
    'csv/src/main/java/dev/elide/truffledata/csv/CsvSink.java',
    # The Java YAML kernel's parser SPI: one abstract method, implemented by each event source.
    'yaml/src/main/java/dev/elide/truffledata/yaml/events/YamlEventSource.java',
}

JSON = 'json/src/main/java/dev/elide/truffledata/json/'
JSON_CLASS = 'dev/elide/truffledata/json/'


def _json_methods(source, *signatures):
    return {JSON + source + '.java': {JSON_CLASS + signature for signature in signatures}}


TAPE = 'tape/src/main/java/dev/elide/truffledata/tape/'
TAPE_CLASS = 'dev/elide/truffledata/tape/'


def _tape_methods(source, *signatures):
    return {TAPE + source + '.java': {TAPE_CLASS + signature for signature in signatures}}


def _yaml_methods(source, *signatures):
    return {'yaml/src/main/java/dev/elide/truffledata/yaml/' + source + '.java':
            {'dev/elide/truffledata/yaml/' + signature for signature in signatures}}


# JVM LCOV cannot execute an SVM pointer intrinsic. Keep the exact method visible in gap reports;
# native_test and consumer_native_smoke exercise these loads under SVM's JIT checks.
# JSON: these run only in a static image (//json/tests:native_test, json_native_smoke and
# //tools/release:json_native_test). On the JVM, JsonSvm.requireRuntime rejects every entry point
# before native code runs, and the word-typed tapes and owners below exist only behind it.
SVM_ONLY_METHODS = {
    # Static bindings exercised by //arrow/tests:native_test and //benchmarks/comparison/arrow:native_smoke.
    'arrow/src/main/java/dev/elide/truffledata/arrow/SvmArrow.java': {
        'dev/elide/truffledata/arrow/SvmArrow::decode ([B[B)I',
        'dev/elide/truffledata/arrow/SvmArrow::encode ([B[B[BZ)I',
    },
    # Static Myna downcalls are exercised by //tools/release:toml_native_test.
    'toml/src/main/java/dev/elide/truffledata/toml/SvmToml.java': {
        'dev/elide/truffledata/toml/SvmToml::parse ([B)Ldev/elide/truffledata/toml/TomlDocument;',
    },
    # YAML has the same static-image split as JSON. These entry points reject the JVM before
    # JaCoCo reaches a probe; YamlContractTest checks rejection, and //yaml/tests:native_test
    # exercises decoding, borrowed and retained results, metadata, streams and release.
    **_yaml_methods('YamlSvm',
        'YamlSvm::open ()Ldev/elide/truffledata/yaml/YamlSession;',
        'YamlSvm::decode ([B)Ldev/elide/truffledata/yaml/YamlMessage;',
        'YamlSvm::decode ([BLdev/elide/truffledata/yaml/YamlOptions;)Ldev/elide/truffledata/yaml/YamlMessage;',
        'YamlSvm::openSession (Ldev/elide/truffledata/yaml/YamlOptions;)Ldev/elide/truffledata/yaml/YamlSession;',
        'YamlSvm::compile (Ldev/elide/truffledata/Schema;Ljava/util/Map;)Ldev/elide/truffledata/yaml/YamlPlan;'),
    # The static-archive provider opens sessions only where it is available: in an image that links
    # the archive (//yaml/tests:native_test). On the JVM YamlSession.open() ranks it, sees it is
    # unavailable and opens the Java kernel instead.
    **_yaml_methods('SvmSessionProvider',
        'SvmSessionProvider::open (Ldev/elide/truffledata/yaml/YamlOptions;)Ldev/elide/truffledata/yaml/YamlSession;'),
    **_yaml_methods('YamlSession',
        'YamlSession::open ()Ldev/elide/truffledata/yaml/YamlSession;'),
    # The hosted Feature of the opt-in cells route runs only inside the image builder;
    # //yaml/cells/tests:native_test (flag on) and :flag_off_image_test (flag off) run it.
    **_yaml_methods('YamlFeature',
        'YamlFeature::afterRegistration (Lorg/graalvm/nativeimage/hosted/Feature$AfterRegistrationAccess;)V'),
    # The image's route holder: initialized by the image builder (where it fails the build if the
    # flag and the Feature disagree) and read only behind YamlSvm.requireRuntime, which rejects the
    # JVM first. //yaml/tests:native_test (flag off) and //yaml/cells/tests:native_test (flag on)
    # run it; //benchmarks/comparison:yaml_svm_cells_unregistered is its negative control.
    **_yaml_methods('SvmRoute',
        'SvmRoute::enabled ()Z',
        'SvmRoute::cells ()Ldev/elide/truffledata/yaml/SvmCells;'),
    **_yaml_methods('SvmSessionBackend',
        # Hooks read by the cells route's static backend (//yaml/cells, CellsSvmSessionBackend);
        # //yaml/cells/tests:native_test runs them in an image built with the flag.
        'SvmSessionBackend::sessionHandle ()Ldev/elide/truffledata/yaml/generated/Yaml$YamlSession;',
        'SvmSessionBackend::resultSlot ()Ldev/elide/truffledata/yaml/generated/Yaml$YamlResult;',
        'SvmSessionBackend::decodeFlags ()I',
        'SvmSessionBackend::compile (Ldev/elide/truffledata/tape/TypedLayout;Ldev/elide/truffledata/yaml/YamlOptions;)Ldev/elide/truffledata/yaml/YamlPlan;',
        'SvmSessionBackend::writeOptions (Ldev/elide/truffledata/yaml/generated/Yaml$YamlOptionsStruct;Ldev/elide/truffledata/yaml/YamlOptions;)V',
        'SvmSessionBackend::checkTyped (ILdev/elide/truffledata/yaml/generated/Yaml$YamlTypedResult;)V',
        'SvmSessionBackend$Storage::inputByte (J)B',
        'SvmSessionBackend$Storage::run ()V',
        'SvmSessionBackend$Storage::span (J)J',
        'SvmSessionBackend$NativeText::entry (J)J',
        'SvmSessionBackend$NativeText::write (Ldev/elide/truffledata/yaml/generated/Yaml$YamlSession;Ldev/elide/truffledata/yaml/generated/Yaml$YamlTextResult;)V',
        'SvmSessionBackend::borrow ()Ldev/elide/truffledata/tape/TapeBorrow;',
        'SvmSessionBackend::check (ILdev/elide/truffledata/yaml/generated/Yaml$YamlResult;)V',
        # Readers of a native result's message, metadata tables and text (generated record accessors).
        'SvmSessionBackend::message (Lorg/graalvm/nativeimage/c/type/CCharPointer;I)Ljava/lang/String;',
        'SvmSessionBackend::metadata (Ldev/elide/truffledata/yaml/generated/Yaml$YamlResult;JJ)Ldev/elide/truffledata/yaml/YamlMetadata;',
        'SvmSessionBackend::text (Ldev/elide/truffledata/yaml/generated/Yaml$YamlResult;II)Ljava/lang/String;',
        'SvmSessionBackend::directories (Z)V',
        'SvmSessionBackend::decode (Ljava/lang/foreign/MemorySegment;J)V',
        'SvmSessionBackend::decode ([BIIILdev/elide/truffledata/tape/TapeTextArena;)V',
        'SvmSessionBackend::release ()V',
        'SvmSessionBackend::reset ()V',
        'SvmSessionBackend::retain ()Ldev/elide/truffledata/tape/TapeOwner;',
        'SvmSessionBackend::retain ()Ldev/elide/truffledata/yaml/YamlMessage;',
        'SvmSessionBackend::streamCreate (II)J',
        'SvmSessionBackend::streamFeed (JLjava/lang/foreign/MemorySegment;)J',
        'SvmSessionBackend::streamFeed (J[BII)I',
        'SvmSessionBackend::streamFinish (J)V',
        'SvmSessionBackend::streamNext (J)I',
        'SvmSessionBackend::streamRelease (J)V',
        'SvmSessionBackend::tape (Ldev/elide/truffledata/yaml/generated/Yaml$YamlResult;)Ldev/elide/truffledata/tape/SvmTape;',
        'SvmSessionBackend::textArena ([B)Ldev/elide/truffledata/tape/TapeTextArena;'),
    **_yaml_methods('SvmYamlMessage',
        'SvmYamlMessage::validate (Lorg/graalvm/word/Pointer;)J',
        'SvmYamlMessage::copyWords (J[JII)V',
        'SvmYamlMessage::copyDirectory (J[JII)V',
        'SvmYamlMessage::create (Lorg/graalvm/word/Pointer;JLdev/elide/truffledata/yaml/YamlMetadata;)Ldev/elide/truffledata/yaml/YamlMessage;',
        'SvmYamlMessage::reader ()Ldev/elide/truffledata/tape/TapeReader;',
        'SvmYamlMessage::lexical (J)J',
        'SvmYamlMessage::lexicalByte (J)B',
        'SvmYamlMessage::release ()V',
        'SvmYamlMessage::nodeCount ()J',
        'SvmYamlMessage::poolSize ()J',
        'SvmYamlMessage::inputSize ()J',
        'SvmYamlMessage::directorySize ()J',
        'SvmYamlMessage::flags ()I',
        'SvmYamlMessage::readWord (J)J',
        'SvmYamlMessage::textByte (ZJ)B',
        'SvmYamlMessage::copyText (ZJ[BII)V',
        'SvmYamlMessage::textWord (ZJI)J',
        'SvmYamlMessage::directoryEntry (J)J',
        'SvmYamlMessage::metadata (J)I',
        'SvmYamlMessage::stringValue (J)Ljava/lang/String;',
        'SvmYamlMessage$Plain::aliases ()Z'),
    # The static-archive plan (truffledata-yaml-native); YamlPlan.compile itself now runs on the
    # session backend of the runtime (the Java kernel on the JVM test class path).
    **_yaml_methods('SvmPlanBackend',
        # Hook read by the cells route's static plan (//yaml/cells, CellsSvmPlanBackend).
        'SvmPlanBackend::handle ()Ldev/elide/truffledata/yaml/generated/Yaml$YamlPlan;',
        'SvmPlanBackend::create (Ldev/elide/truffledata/tape/TypedLayout;Ldev/elide/truffledata/yaml/YamlOptions;)Ldev/elide/truffledata/yaml/YamlPlan;',
        'SvmPlanBackend::decode ([B[Ldev/elide/truffledata/Schema;)Ldev/elide/truffledata/tape/TypedOwner;',
        'SvmPlanBackend::release ()V'),
    **_yaml_methods('SvmTypedOwner',
        'SvmTypedOwner::bits (J)J',
        'SvmTypedOwner::text (J)Ljava/lang/String;',
        'SvmTypedOwner::copyText (J)Ljava/lang/String;',
        'SvmTypedOwner::present (J)J',
        'SvmTypedOwner::nulls (J)J',
        'SvmTypedOwner::slotBase (J)I',
        'SvmTypedOwner::plan (J)I',
        'SvmTypedOwner::slot (J)Ldev/elide/truffledata/yaml/generated/Yaml$YamlScalarSlot;',
        'SvmTypedOwner::entry (J)Ldev/elide/truffledata/yaml/generated/Yaml$YamlRecordEntry;',
        'SvmTypedOwner::release ()V',
        'SvmTypedOwner::format ()Ldev/elide/truffledata/tape/TapeFormat;'),
    # The no-argument form is the static-image entry point (the kernel is linked; no library path).
    # It delegates to loadNative(null), which on the JVM test class path always throws because no
    # native backend is present, so JaCoCo records no probe although CsvFusedTest calls it.
    # //tools/release:csv_kernel_native_test runs it in an image.
    'csv/src/main/java/dev/elide/truffledata/csv/CsvIndexing.java': {
        'dev/elide/truffledata/csv/CsvIndexing::loadNative ()Ldev/elide/truffledata/csv/CsvIndexing$Provider;',
    },
    # Hosted registration runs during the //adapters/tests:native_test image build.
    **_json_methods('JsonInputFeature',
        'JsonInputFeature::afterRegistration (Lorg/graalvm/nativeimage/hosted/Feature$AfterRegistrationAccess;)V'),
    # The opt-in cells route's flag holder (truffledata.json.cells). Its JVM half runs on this lane
    # (JvmScopedTest.cellsRouteIsOptInAndNeedsItsArtifact); the image's cells singleton exists only
    # in an image built with the flag and JsonCellsFeature (//json/cells/tests:native_test).
    **_json_methods(
        'JsonCellsRoute',
        'JsonCellsRoute::svm ()Ldev/elide/truffledata/json/JsonCellsRoute$Svm;',
    ),
    # Static entry points: each throws from requireRuntime (a callee) on the JVM, so JaCoCo records
    # no probe even though JvmScopedTest and FfmAcceptanceTest call them; the rest is the native
    # decode, ABI check, result publication and release that only an image can link.
    **_json_methods(
        'JsonSvm',
        'JsonSvm::open ()Ldev/elide/truffledata/json/JsonDecoder;',
        'JsonSvm::decode ([B)Ldev/elide/truffledata/json/JsonMessage;',
        'JsonSvm::decode ([BLdev/elide/truffledata/json/JsonLimits;)Ldev/elide/truffledata/json/JsonMessage;',
        'JsonSvm::adopt (JJJLjava/lang/Runnable;)Ldev/elide/truffledata/json/JsonMessage;',
        'JsonSvm::verifyAbi ()V',
        'JsonSvm::publish (Ldev/elide/truffledata/json/generated/Json$JsonResult;Ljava/lang/Runnable;)'
        'Ldev/elide/truffledata/json/JsonMessage;',
        'JsonSvm::release (J)V',
        # The opt-in cells route's pinned decode (//json/cells/tests:native_test; flag off it folds away).
        'JsonSvm::cellsDecode ([BLdev/elide/truffledata/json/JsonLimits;Ldev/elide/truffledata/json/generated/Json$JsonResult;)I',
        'JsonSvm::adoptResult (Ldev/elide/truffledata/json/generated/Json$JsonResult;)Ldev/elide/truffledata/json/JsonMessage;',
        # Result accessors (Myna v4 descriptor, side tables, retained input) and the session's
        # rebindable borrow reader (JSON performance ledger V1; was JsonSvm::borrow).
        'JsonSvm::descriptor (Ldev/elide/truffledata/json/generated/Json$JsonResult;)Lorg/graalvm/word/Pointer;',
        'JsonSvm$Borrows::borrow (Ldev/elide/truffledata/json/generated/Json$JsonResult;)Ldev/elide/truffledata/tape/TapeBorrow;',
        # The decoder handle returned by open() and the lexical table built by publish().
        'JsonSvm$1::decode ([BLdev/elide/truffledata/json/JsonLimits;)Ldev/elide/truffledata/json/JsonMessage;',
        'JsonSvm$1::adopt (Ljava/lang/foreign/MemorySegment;JLjava/lang/Runnable;)'
        'Ldev/elide/truffledata/json/JsonMessage;',
        'JsonSvm$1::compile (Ldev/elide/truffledata/Schema;Ljava/util/Map;)Ldev/elide/truffledata/json/JsonPlan;',
        'JsonSvm$1::bind (Ldev/elide/truffledata/json/JsonStaticPlan;)Ldev/elide/truffledata/json/JsonPlan;',
        'JsonSvm$1::close ()V',
    ),
    # The fused retained JSON owner embeds native pointers; its storage operations run in
    # //json/tests:native_test and the retained/interop allocation cells of json_native_smoke.
    **_json_methods(
        'SvmJsonMessage',
        'SvmJsonMessage::reader ()Ldev/elide/truffledata/tape/TapeReader;',
        'SvmJsonMessage::release ()V',
        'SvmJsonMessage::nodeCount ()J',
        'SvmJsonMessage::poolSize ()J',
        'SvmJsonMessage::inputSize ()J',
        'SvmJsonMessage::directorySize ()J',
        'SvmJsonMessage::flags ()I',
        'SvmJsonMessage::readWord (J)J',
        # Native pointer hint edge cases run in SvmAcceptance.nativeDirectoryHints.
        'SvmJsonMessage::directoryKey (JILdev/elide/truffledata/tape/TapeKey;)J',
        'SvmJsonMessage::textByte (ZJ)B',
        'SvmJsonMessage::copyText (ZJ[BII)V',
        'SvmJsonMessage::textWord (ZJI)J',
        'SvmJsonMessage::directoryEntry (J)J',
        'SvmJsonMessage::copyWords (J[JII)V',
        'SvmJsonMessage::copyDirectory (J[JII)V',
        'SvmJsonMessage::metadata (J)I',
        'SvmJsonMessage::stringValue (J)Ljava/lang/String;',
        'SvmJsonMessage$Adopted::release ()V',
    ),
    # Static-image session backend: open() throws from requireRuntime on the JVM (JvmScopedTest
    # asserts it), so the SVM backend and its text arenas run only in //json/tests:native_test
    # (SvmAcceptance.sessions/textArenas/utf16Input, CompiledReads.borrowed). The backend-neutral
    # session methods run on the JVM through JsonJvm.openSession (Task E1).
    **_json_methods(
        'JsonSession',
        'JsonSession::open ()Ldev/elide/truffledata/json/JsonSession;',
        'JsonSession::open (Ldev/elide/truffledata/json/JsonLimits;)Ldev/elide/truffledata/json/JsonSession;',
        'JsonSession$SvmBackend::create (Ldev/elide/truffledata/json/JsonLimits;)'
        'Ldev/elide/truffledata/json/JsonSession$SvmBackend;',
        'JsonSession$SvmBackend::decode ([BIIILdev/elide/truffledata/tape/TapeTextArena;)V',
        'JsonSession$SvmBackend::validate ([B)V',
        'JsonSession$SvmBackend::call ([BIIILdev/elide/truffledata/json/JsonSession$SvmTextArena;)V',
        'JsonSession$SvmBackend::decode (Ljava/lang/foreign/MemorySegment;J)V',
        'JsonSession$SvmBackend::textCapacity (IIZ)J',
        'JsonSession$SvmBackend::textArena ([B)Ldev/elide/truffledata/tape/TapeTextArena;',
        'JsonSession$SvmBackend::borrow ()Ldev/elide/truffledata/tape/TapeBorrow;',
        'JsonSession$SvmBackend::retain ()Ldev/elide/truffledata/json/JsonMessage;',
        # javac's bridge for TapeSession.Backend<JsonMessage>.retain (erased to TapeOwner).
        'JsonSession$SvmBackend::retain ()Ldev/elide/truffledata/tape/TapeOwner;',
        'JsonSession$SvmBackend::reset ()V',
        'JsonSession$SvmBackend::release ()V',
        'JsonSession$SvmTextArena::entry (J)J',
        'JsonSession$SvmTextArena::bytes ()[B',
        # Streams through the static-image backend (Task F2; SvmAcceptance.streams). The JVM lane
        # runs the same JsonStream/JsonSession stream methods through JvmSessionBackend.
        'JsonSession$SvmBackend::streamCreate (II)J',
        'JsonSession$SvmBackend::streamFeed (J[BII)I',
        'JsonSession$SvmBackend::streamFeed (JLjava/lang/foreign/MemorySegment;)J',
        'JsonSession$SvmBackend::streamFinish (J)V',
        'JsonSession$SvmBackend::streamNext (J)I',
        'JsonSession$SvmBackend::streamSkip (J)I',
        'JsonSession$SvmBackend::streamTruncatedBytes (J)J',
        'JsonSession$SvmBackend::streamRelease (J)V',
    ),
    # The default (0) is the static-image backend's: only JvmSessionBackend overrides it (Task E2).
    # Moved with the shared session (was JsonSession$Backend::criticalDecodes).
    **_tape_methods('TapeSession', 'TapeSession$Backend::criticalDecodes ()J'),
    # A borrow's assumption is requested only by cached compiled reads of a borrowed view
    # (CompiledReads.borrowed on SVM); the JVM coverage lane runs no compiled code. (Was JsonBorrow.)
    **_tape_methods('TapeBorrow', 'TapeBorrow::assumptionName ()Ljava/lang/String;'),
    # Strings over a session text arena: written only by static-image session parses whose sink
    # asks for shared text (SvmAcceptance.textArenas); JVM sessions write no text arena.
    **_tape_methods(
        'TapeTextArena',
        'TapeTextArena::array ()[B',
        'TapeTextArena::rawArray ()[B',
        'TapeTextArena::rawEntry (J)J',
        'TapeTextArena::markShared ()V',
    ),
    # Static typed plans: compile throws from requireRuntime on the JVM (JvmScopedTest asserts it);
    # JVM plans compile through JsonJvm and its own backend instead.
    **_json_methods(
        'JsonPlan',
        'JsonPlan::compile (Ldev/elide/truffledata/Schema;)Ldev/elide/truffledata/json/JsonPlan;',
        'JsonPlan::compile (Ldev/elide/truffledata/Schema;Ljava/util/Map;)Ldev/elide/truffledata/json/JsonPlan;',
        'JsonPlan::bind (Ldev/elide/truffledata/tape/TypedLayout;Ldev/elide/truffledata/json/JsonArenaTemplate;)'
        'Ldev/elide/truffledata/json/JsonPlan;',
        'JsonPlan$SvmBackend::create (Ldev/elide/truffledata/json/JsonArenaTemplate;)'
        'Ldev/elide/truffledata/json/JsonPlan$SvmBackend;',
        'JsonPlan::create (Ldev/elide/truffledata/tape/TypedLayout;)Ldev/elide/truffledata/json/JsonPlan;',
        'JsonPlan$SvmBackend::create (Ldev/elide/truffledata/tape/TypedLayout;)'
        'Ldev/elide/truffledata/json/JsonPlan$SvmBackend;',
        'JsonPlan$SvmBackend::decode ([B[Ldev/elide/truffledata/Schema;)Ldev/elide/truffledata/tape/TypedOwner;',
        'JsonPlan$SvmBackend::release ()V',
    ),
    # The image template uses a stack value and a pinned reference only on SVM.
    **_json_methods('JsonArenaTemplate',
        'JsonArenaTemplate::bind (Ldev/elide/truffledata/json/generated/Json$JsonPlan;)V'),
    # Direct static binding is covered by //tests/jsonplans:native_test through JsonSvm.
    **_json_methods('JsonStaticPlan',
        'JsonStaticPlan::bind ()Ldev/elide/truffledata/json/JsonPlan;'),
    # The compact reader's pointer operations and bulk transcoder execute only in native images.
    **_tape_methods(
        'SvmTape',
        'SvmTape::rebind (Lorg/graalvm/word/Pointer;)V',
        'SvmTape::nodeCount ()J',
        'SvmTape::poolSize ()J',
        'SvmTape::inputSize ()J',
        'SvmTape::directorySize ()J',
        'SvmTape::flags ()I',
        'SvmTape::decodeUtf8 (Lorg/graalvm/word/Pointer;I)Ljava/lang/String;',
        'SvmTape::readWord (J)J',
        # Both the standalone reader and fused owner are covered by nativeDirectoryHints.
        'SvmTape::directoryKey (JILdev/elide/truffledata/tape/TapeKey;)J',
        'SvmTape::directoryKey (Lorg/graalvm/word/Pointer;Lorg/graalvm/word/Pointer;'
        'Lorg/graalvm/word/Pointer;JILdev/elide/truffledata/tape/TapeKey;)J',
        'SvmTape::textByte (ZJ)B',
        'SvmTape::copyText (ZJ[BII)V',
        'SvmTape::copyText (Lorg/graalvm/word/Pointer;JJ[BII)V',
        'SvmTape::textWord (ZJI)J',
        'SvmTape::directoryEntry (J)J',
        'SvmTape::copyWords (J[JII)V',
        'SvmTape::copyDirectory (J[JII)V',
        'SvmTape::copyMetadata (J[III)V',
        'SvmTape::copyWords (Lorg/graalvm/word/Pointer;JJ[JII)V',
        'SvmTape::metadata (J)I',
        'SvmTape::stringValue (J)Ljava/lang/String;',
    ),
    # Word-accessor typed owner; constructed only by the static plan backend.
    **_json_methods(
        'SvmTypedOwner',
        'SvmTypedOwner::bits (J)J',
        'SvmTypedOwner::text (J)Ljava/lang/String;',
        'SvmTypedOwner::copyText (J)Ljava/lang/String;',
        # Guest text access on static JSON records (SvmAcceptance).
        'SvmTypedOwner::copyUtf8 (J)[B',
        'SvmTypedOwner::copyBytes (Ldev/elide/truffledata/json/generated/Json$JsonScalarSlot;)[B',
        'SvmTypedOwner::present (J)J',
        'SvmTypedOwner::nulls (J)J',
        'SvmTypedOwner::slotBase (J)I',
        'SvmTypedOwner::plan (J)I',
        'SvmTypedOwner::release ()V',
        # Format name for its closed/thread messages (YAML plan Task 4).
        'SvmTypedOwner::format ()Ldev/elide/truffledata/tape/TapeFormat;',
    ),
}

# Methods the JVM coverage lane cannot reach on HotSpot although they are not SVM code. Each entry
# names why; nothing else is exempt.
JVM_UNREACHABLE_METHODS = {
    # Defensive extent guard: every borrowed read follows a native-verified slab and a Java-side
    # verifier, so no public call can present an offset outside the retained extent.
    'protobuf-buffa/src/main/java/dev/elide/truffledata/buffa/SlabSession.java': {
        'dev/elide/truffledata/buffa/SlabSession::outside ()Ljava/lang/IndexOutOfBoundsException;',
    },
    # Synthetic tag cursors expose resolved URI text but no source token: lexical() is always0,
    # so rawText rejects before a byte accessor can run. Tag view/snapshot/lifetime hooks are tested.
    **_tape_methods('AliasExport', 'AliasExport$1::lexicalByte (J)B'),
    # Defensive export guards, built outside the hot loop: decoders cap nesting below MAX_DEPTH and
    # publish only known node kinds, so no decoded tape reaches either.
    'truffle/src/main/java/dev/elide/truffledata/tape/TapeExportNode.java': {
        'dev/elide/truffledata/tape/TapeExportNode::depthLimit (Ldev/elide/truffledata/tape/TapeOwner;)Ljava/lang/IllegalStateException;',
        'dev/elide/truffledata/tape/TapeExportNode::unknownKind (Ldev/elide/truffledata/tape/TapeOwner;)Ljava/lang/IllegalStateException;',
    },
    # Compiled-code fallback for a non-constant TypedAccess: the interpreter reports every value as a
    # partial-evaluation constant (so it takes walkExploded), and the coverage lane excludes JIT.
    # Exercised on SVM by the dynamic NestedReads root in json/tests/CompiledReads.java.
    'truffle/src/main/java/dev/elide/truffledata/tape/TypedAccess.java': {
        'dev/elide/truffledata/tape/TypedAccess::walk (Ldev/elide/truffledata/tape/TypedRecord;)J',
    },
    # The borrowed lexical holder owns no native result and is never released independently.
    # Retained results override run() with the actual release, covered by YamlIntegrationTest.
    **_yaml_methods('JvmSessionBackend', 'JvmSessionBackend$Storage::run ()V'),
}

def analyze(text):
    summary = {}
    for record in text.split('end_of_record'):
        lines = record.splitlines()
        source = next((line[3:] for line in lines if line.startswith('SF:')), None)
        if source is None:
            continue
        hits = {int(line[3:].split(',')[0]): int(line.split(',')[1])
                for line in lines if line.startswith('DA:')}
        starts = {line.split(',', 1)[1]: int(line[3:].split(',', 1)[0])
                  for line in lines if line.startswith('FN:')}
        functions = {line.split(',', 1)[1]: int(line[5:].split(',', 1)[0])
                     for line in lines if line.startswith('FNDA:')}
        # Ignore constructors and abstract/interface declarations (LCOV start line zero).
        methods = {name: count for name, count in functions.items()
                   if '::<init>' not in name and '::<clinit>' not in name
                   and starts.get(name, 1) != 0}
        branches = [line[5:].split(',') for line in lines if line.startswith('BRDA:')]
        summary[source] = {
            'branches_hit': sum(parts[3] not in ('0', '-') for parts in branches),
            'branches_total': len(branches),
            'uncovered_branches': [parts[:3] for parts in branches if parts[3] in ('0', '-')],
            'lines_hit': sum(count > 0 for count in hits.values()),
            'lines_total': len(hits),
            'uncovered_lines': [line for line, count in hits.items() if count == 0],
            'methods_hit': sum(count > 0 for count in methods.values()),
            'methods_total': len(methods),
            'uncovered_methods': [name for name, count in methods.items() if count == 0],
        }
    return summary


def enforce(summary):
    for source in sorted(ACCESS_SOURCES):
        entry = summary.get(source)
        if not entry or (not entry['methods_total'] and source not in DECLARATION_ONLY_SOURCES):
            raise ValueError('Missing access-method coverage: ' + source)
        exempt = SVM_ONLY_METHODS.get(source, set()) | JVM_UNREACHABLE_METHODS.get(source, set())
        missing = set(entry['uncovered_methods']) - exempt
        if missing:
            raise ValueError('Uncovered access methods in ' + source + ': ' + ', '.join(sorted(missing)))


def main():
    summary = analyze(Path('build/reports/coverage/lcov.info').read_text())
    Path('build/reports/coverage/gaps.json').write_text(json.dumps(summary, indent=2) + '\n')
    for source, counts in sorted(summary.items()):
        print(f"{counts['lines_hit']}/{counts['lines_total']} lines, "
              f"{counts['methods_hit']}/{counts['methods_total']} methods: {source}")
    enforce(summary)


if __name__ == '__main__':
    main()
