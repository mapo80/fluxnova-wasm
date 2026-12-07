# Building from source

## Requirements

| | Linux x86_64 | macOS arm64 |
|---|---|---|
| Shell tools | bash, curl, tar, python3 (3.8+), git | same (Xcode command line tools) |
| C toolchain | gcc / build-essential (for the GraalVM build) | clang (Xcode CLT) |
| Node.js | 22 or later | 22 or later |
| Disk | about 9 GB the first time (about 2 GB afterwards) | same |

Nothing else needs to be installed: the JDK used to build GraalVM (labsjdk CE), GraalVM itself, Binaryen and the Maven
artifacts are downloaded and verified by the scripts.

## Commands

```sh
scripts/build.sh                 # produces dist/
scripts/build.sh --debug         # keeps function names in the wasm (readable stack traces)
WASM_OPT_LEVEL=none scripts/build.sh   # skip wasm-opt
```

Environment variables:

| Variable | Default | Meaning |
|---|---|---|
| `FLUXNOVA_WASM_CACHE` | `.cache/` | downloads, toolchain, GraalVM build (share it between checkouts) |
| `FLUXNOVA_WASM_BUILD` | `build/` | intermediate files |
| `KEEP_GRAAL_BUILD` | `0` | keep the 5 GB mx output to rebuild GraalVM incrementally |
| `WASM_OPT_LEVEL` | `-O1` | Binaryen optimization level, or `none` |

## What happens

1. **GraalVM with Web Image, from source** (`scripts/build-graalvm.sh`). The tarball of `oracle/graal` at tag
   `vm-25.6.5.1` and `mx` 7.88.0 are downloaded and verified (SHA-256 in `versions.env`); `mx fetch-jdk` installs the
   labsjdk CE version that the tag's `common.json` names; `mx build` in `web-image/` compiles GraalVM, Native Image and
   Web Image. The finished GraalVM home (about 1 GB) is kept in the cache; the next builds skip this step.
2. **Jars**: every artifact of `deps.lock`, section `engine`, is downloaded from Maven Central and verified.
3. **H2 repackaging** (`scripts/prepare_h2.py`): see "Problems solved" below.
4. **Host classes**: `javac` for the host, the WebAssembly entry point (needs the `org.graalvm.webimage.api` module)
   and the substitution (needs `org.graalvm.nativeimage`).
5. **native-image --tool:svm-wasm** with the committed reachability metadata (`native/engine/`) produces
   `fluxnova-engine.js` (loader) and `fluxnova-engine.js.wasm`.
6. **wasm-opt -O1** shrinks the module (see [performance.md](performance.md)).
7. **Packaging** (`scripts/package.sh`): the loader's self-start is replaced by a registration function
   (`scripts/patch_wrapper.py`), the API, types and license files are copied, gzip and brotli versions and SHA-256
   checksums are written.

Measured on an Apple M-series laptop: GraalVM from source about 2 min 15 s (first time only), engine image about
75 s, packaging about 30 s. On GitHub's `ubuntu-latest` runners expect several times longer for the first GraalVM build.

## Problems solved

Making the full engine run in WebAssembly took five adjustments. None of them modifies Fluxnova or GraalVM.

1. **H2's asynchronous file system.** Native Image analyses every class reachable from the code, including H2's
   file-system providers, which H2 loads by name. One of them uses `AsynchronousFileChannel`, which the in-browser file
   system of Web Image does not implement, and the analysis failed. H2 tolerates missing providers ("the files may be
   excluded in purpose"), so the classes of `org/h2/store/fs/async/` are left out of the jar. The database is in memory
   and never uses them.
2. **Compressed resources and zlib.** H2 ships its messages inside `data.zip` and reads it with `ZipInputStream`, i.e.
   `java.util.zip.Inflater`, i.e. native zlib, which WebAssembly does not have. H2 falls back to plain resources when
   `data.zip` is absent, so the zip entries are stored as plain jar entries.
3. **Resource-bundle getters.** With the default localization support, Native Image stores an array of method
   pointers for resource bundles in the image heap. The WebAssembly heap writer does not handle arrays of method
   pointers in this version and the build stopped with "Expected an ImageHeapConstant, found PatchedWordConstant".
   The option `-H:-LocalizationSubstituteLoadLookup` selects the other localization implementation, which has no such
   array.
4. **Caller-sensitive access checks.** WebAssembly in a browser cannot walk the stack, so Web Image makes
   `Reflection.getCallerClass()` return `null` and removes the access checks that depend on it, except one:
   the Native Image substitutions of `AtomicXFieldUpdater` still call `Reflection.ensureMemberAccess(caller, ...)`.
   `java.sql.SQLException` creates such an updater in its static initializer, so every JDBC driver failed to load with
   a `NullPointerException`. A one-method substitution (`host/src/substitutions`) turns that check into a no-op, like
   the other checks Web Image already removes.
5. **Reflection metadata.** A closed-world image must know in advance which classes, constructors, methods, fields,
   resources and resource bundles are used reflectively; anything else fails at run time, and only on the paths that
   use it. The metadata in `native/engine/` has three parts, merged by `scripts/collect-metadata.sh`:
   - what the Native Image tracing agent records while the self test, the benchmark and every integration scenario run
     on a JVM;
   - `native/engine-additions.json`: three fields read by atomic field updaters and the H2 resources, which the agent
     cannot observe;
   - `native/engine-reflection-families.json`, written by `Cli reflection-metadata` (`ReflectionFamilies`): every place
     where the engine reaches a class by reflection, grouped in families and **derived from the engine's own code**
     (class hierarchy, configuration, MyBatis mappings, expression functions, jar contents), so that a path no
     recording executed works too.

   | Family | What the engine does by reflection | Derived from | Registered |
   |---|---|---|---|
   | exceptions | `EnsureUtil` and `ReflectUtil` create the engine's exceptions from their class and a message | every `Throwable` of the engine jars | constructors |
   | loggers | `BaseLogger.createLogger` instantiates logger classes | every subclass of `BaseLogger` | constructors |
   | managers | `GenericManagerFactory` instantiates session classes on first use | the configured session factories, every `Session` class | constructors |
   | delegates | `ClassDelegateUtil`, `BpmnParse`, `DelegateFormFieldValidator` instantiate classes named in a model | engine classes implementing the delegate, listener, form handler and validator interfaces | constructors, fields |
   | mybatis | MyBatis reads and writes entity properties | every type of the MyBatis mappings, with superclasses | all members |
   | queries | dynamic SQL (OGNL) and the MyBatis reflector read query parameters | every query and query parameter class, and the types of their properties | all members |
   | expressions | the JUEL bean resolver calls methods on values and context objects | the expression functions (`now()`, `dateTime()`, ...), the variable value types, every variable scope (execution, task, ...), and every type their public methods return, with the engine's implementations of the interfaces among them (the services and queries reached from an execution) | public methods, with supertypes |
   | serialization | object variables are stored with Java serialization | serializable types of the expression family and of the engine's variable values, and the types of their fields | serializable |
   | services | `ServiceLoader` providers (script engine, expression factory, FEEL value mapper) | `META-INF/services` of the engine jars | constructors |
   | resources | resources and bundles read by name: schemas, H2 scripts, messages; joda-time zone data and messages (cycle timers, `dateTime()`); the Scala runtime's `library.properties` | the jars' resources | resources and bundles |

   Two checks keep it complete. `Cli reflection-check` (run by `scripts/build.sh` before compiling, and as a unit test)
   fails when the committed metadata misses a member of a family, for example after a Fluxnova update. The integration
   test `tests/integration/reflection.test.mjs` performs, in WebAssembly and on the JVM, the engine's reflective
   operation on every member of every family (create the exception with a message; check that every constructor and
   method can be invoked, by calling it with a receiver of the wrong class, which is rejected before any code runs;
   list the fields; write and read serialized values; open the resource or bundle) and requires identical reports. On
   a module built with the recorded metadata only, it reports differences in all eleven families.

   In 0.1.0 the metadata was the recorded part only, and paths that no recording had executed failed in WebAssembly
   only: updating an existing variable failed with a persistence error; an unknown process key raised
   `ENGINE-09008 Exception while instantiating class 'NullValueException'` instead of the `NullValueException`;
   expressions could not call methods on text, numbers or dates (`${name.toUpperCase()}`, `${dateTime().plusDays(1)}`)
   nor store a `dateTime()` result.

## Updating versions

- **Fluxnova** (or any jar): change the version and hash in `deps.lock`, run `scripts/collect-metadata.sh`, rebuild,
  run all tests and the suite.
- **GraalVM**: change `GRAAL_TAG`, `GRAAL_COMMIT`, `GRAAL_SOURCE_SHA256` and, if the tag requires it, `MX_VERSION`
  in `versions.env`. Check that `scripts/patch_wrapper.py` still finds the self-start statement of the loader.
- `scripts/check-repo.sh`, the unit tests, the integration tests, the browser tests and the suite baseline
  (`suite/baseline.json`) are the safety net.

## Why a release tag and not a GraalVM binary

GraalVM Community binaries do not contain Web Image (`native-image --tool:svm-wasm` answers "Unknown name in option
specification"). Oracle GraalVM binaries do, but under the GraalVM Free Terms and Conditions, which do not cover
redistribution in a product you charge for. Web Image is open source in `oracle/graal` (`web-image/`, GPLv2 with the
Classpath Exception) and builds cleanly at the release tag `vm-25.6.5.1`, the source of GraalVM Community 25.6.5.1.
