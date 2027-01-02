# Expose the release scripts from the same source revision as the build.
exports_files([
    "ci/elide/build-ee.py",
    "ci/elide/sanitizer-natives.py",
    "ci/elide/check-sanitizer-natives.sh",
    "ci/elide/sanitizer-probe.c",
    "ci/elide/check-sanitizer-resources.py",
    "ci/elide/SanitizerNativeResourcesProbe.java",
    "ci/elide/LinkCheck.java",
    "ci/elide/install-blocked-certs.py",
    "ci/elide/blocked.certs",
    "ci/elide/smoke-ee.sh",
    "ci/elide/check-jdwp.sh",
    "ci/elide/check-maven-closure.py",
    "ci/elide/natives.py",
    "ci/elide/check-llvm-backend.sh",
])
filegroup(
    name = "smoke_inputs",
    srcs = [
        "ci/elide/check-blocked-certs.sh",
        "ci/elide/CheckBlockedCerts.java",
        "ci/elide/check-shenandoah-metaspace.sh",
        "substratevm/src/native-image-tests/shenandoah/RuntimeMetaspaceProbe.java",
        "substratevm/src/native-image-tests/shenandoah/RuntimeLoadedPayload.java",
    ],
    visibility = ["//visibility:public"],
)
