@0xbc58652676ef6e3c;
using Java = import "/capnp/java.capnp";
$Java.package("example.staticplans");
$Java.outerClassname("SampleSchema");
struct Sample {
  id @0 :Int64;
  payload @1 :Data;
}
