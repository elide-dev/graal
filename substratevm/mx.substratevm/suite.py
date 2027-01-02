# pylint: disable=line-too-long
suite = {
    "mxversion": "7.89.0",
    "name": "substratevm",
    "version_from" : "compiler",
    "release_from" : "compiler",
    "url" : "https://github.com/oracle/graal/tree/master/substratevm",

    "groupId" : "org.graalvm.nativeimage",
    "developer": {
        "name": "GraalVM Development",
        "email": "graalvm-dev@oss.oracle.com",
        "organization": "Oracle Corporation",
        "organizationUrl": "http://www.graalvm.org/",
    },
    "scm" : {
        "url" : "https://github.com/oracle/graal",
        "read" : "https://github.com/oracle/graal.git",
        "write" : "git@github.com:oracle/graal.git",
    },

    "defaultLicense" : "GPLv2-CPE",

    "versionConflictResolution": "latest",

    "javac.lint.overrides": "-path",

    "imports": {
        "suites": [
            {
                "name": "compiler",
                "subdir": True,
            },
            {
                "name": "espresso-shared",
                "subdir": True,
            },
        ]
    },

    "libraries" : {
        # Build tools for the POSIX bindings and the terminus-myna interoperability tests.
        "SVM_MYNA" : {
            "urls" : ["https://github.com/elide-dev/myna/archive/b34f9a35b7ec3028487aa41c88fde3c9164f26ea.tar.gz"],
            "digest" : "sha512:42b359f7e873145dccb83f7c2525095a7b51b69ed5395303e20e3670c51a9ace4a47ff72168adc2b8b6e28ca28b7b963a90f007e1b687438cbb8c2d05a2ceb46",
            "packedResource" : True,
        },
        "SVM_MYNA_JSPECIFY" : {
            "digest" : "sha512:8f5ca6f5c25ee353bfbe3e5e5cd9847b3b3ed1e954a14a52c9aa016c673e02bfbc2e0f9308ad576c2a58720f8bf2139ad9883c7a881050fe96a2f87e2e623711",
            "maven" : {
                "groupId" : "org.jspecify",
                "artifactId" : "jspecify",
                "version" : "1.0.1",
            },
        },
        "RENAISSANCE_HARNESS_v0.9" : {
            "urls" : ["https://lafo.ssw.uni-linz.ac.at/pub/graal-external-deps/renaissance/renaissance-harness_v0.9.0.tar.gz"],
            "digest" : "sha512:068207adf6bbd0a934429f7d6ddba8810e55992d06e131479658a7933bb352ea892d4304f745806dc342a6f7187a434ff2f106c6f8a6ee35ee696ea4fc998f7b",
            "packedResource": True,
        },
        "RENAISSANCE_HARNESS_v0.10" : {
            "urls" : ["https://lafo.ssw.uni-linz.ac.at/pub/graal-external-deps/renaissance/renaissance-harness_v0.10.0.tar.gz"],
            "digest" : "sha512:f19f858ee491b61f4537126336b80c901896ecba6fdb1ce052c4f61d3249cc84730f8f44b77c679faceeee92a3874343ae596f0d91017d4fd215f90f9f33f31b",
            "packedResource": True,
        },
        "RENAISSANCE_HARNESS_v0.11" : {
            "urls" : ["https://lafo.ssw.uni-linz.ac.at/pub/graal-external-deps/renaissance/renaissance-harness_v0.11.0.tar.gz"],
            "digest" : "sha512:23b40b3507f3af124a769d1f91b129ab3a3f4790eb615ad988578f2d21f78454f356c1289f3217cf569cb6d04d88fc37de1eb3dbc3122381328adbcd17de597a",
            "packedResource": True,
        },
        "RENAISSANCE_HARNESS_v0.12" : {
            "urls" : ["https://lafo.ssw.uni-linz.ac.at/pub/graal-external-deps/renaissance/renaissance-harness_v0.12.0.tar.gz"],
            "digest" : "sha512:4592b04fa10e8dc41a2423c62118b4740e4ae35ffc6a87b4b0de2764b41b5139cc04e9ea67144f5df09bd87262dcf24d693c2a296f94c83004e7513232ef3a1a",
            "packedResource": True,
        },
        "RENAISSANCE_HARNESS_v0.13" : {
            "urls" : ["https://lafo.ssw.uni-linz.ac.at/pub/graal-external-deps/renaissance/renaissance-harness_v0.13.0.tar.gz"],
            "digest" : "sha512:11b1c1effbca954948e8b51657c36aed60a806e4e5ded8a7eac8247cd217d05b6d0b761f6341438d137dfc18e16546e01e687f70a1a8cedbfbbc44e917dbf3aa",
            "packedResource": True,
        },
        "SPARK_BREEZE_PATCHED" : {
            "urls" : ["https://lafo.ssw.uni-linz.ac.at/pub/graal-external-deps/breeze_2.11-0.11.2-patched.jar"],
            "digest" : "sha512:754c06ddd1be0938d421ff332328e05ab754ea8fe95620c5d387fdf4bda6193455498ab82c6b449abadb7ca4aea4defc42ed00deb71fc40dfc619644b40990c3",
        },
        "XERCES_IMPL" : {
            "digest" : "sha512:abc3cc088fba82c3ad02e18f8664c1aebed018cf39b835824ec2ff2eb9bf9ca4521d805ddfcb112cdfbd0e2ac093a7be1261e7c3d99560d30f8888da4ab0cc85",
            "maven" : {
                "groupId" : "xerces",
                "artifactId" : "xercesImpl",
                "version" : "2.6.2-jaxb-1.0.6",
           },
        },
        "LLVM_WRAPPER_SHADOWED": {
            "digest" : "sha512:bcb73fed249ef14e61b7be4153cede889de7aba4344884a54a84fc2d78f59a0b56b5045f390c378ffb727f454f26e48f92d2f6d4bad8a94ff05ad3949335c7f6",
            "sourceDigest" : "sha512:31796d30a17df22e6624300f360cef39ce4a8ab06605d31fa4809f16ce347ebfa94e87e2ddedaf4d6e7b7682fa3192d8561bb056d797f09b27c101a9a0d98cde",
            "dependencies" : ["JAVACPP_SHADOWED"],
            # Only the original LLVM backend needs the native bytedeco bindings. Windows x64
            # and Apple Silicon use the portable Java classes for compilation. Requiring the
            # missing Windows native JARs makes mx prune both backend projects.
            "os_arch": {
                "windows": {
                    "<others>": {},
                },
                "darwin": {
                    "aarch64": {},
                    "amd64": {
                        "dependencies": ["LLVM_PLATFORM_SPECIFIC_SHADOWED", "JAVACPP_PLATFORM_SPECIFIC_SHADOWED"],
                    },
                },
                "<others>": {
                    "<others>": {
                        "dependencies": ["LLVM_PLATFORM_SPECIFIC_SHADOWED", "JAVACPP_PLATFORM_SPECIFIC_SHADOWED"],
                    },
                },
            },
            "urlbase": "https://lafo.ssw.uni-linz.ac.at/pub/graal-external-deps/native-image",
            "urls": ["{urlbase}/llvm-shadowed-13.0.1-1.5.7.jar"],
            "sourceUrls": ["{urlbase}/llvm-shadowed-13.0.1-1.5.7-sources.jar"],
            "license" : "GPLv2-CPE",
            "moduleName" : "com.oracle.svm.shadowed.org.bytedeco.llvm"
        },
        "JAVACPP_SHADOWED": {
            "digest" : "sha512:2b1d23f4c00f1ee04546aee4467622f78b0cca8d231e9bcb77e507ad6a3afb8bdad31a956d7a8bed801eae44c6f70215bf8f891156521768d9ee9726b3fd860f",
            "sourceDigest" : "sha512:b84f22e2bd85407eb60fb6923d708d1928249064e2e405954558392f295fcb167738d095f4c926c4a470068409cb1db45d2da7729d1650769a68aa237492793f",
            "urlbase": "https://lafo.ssw.uni-linz.ac.at/pub/graal-external-deps/native-image",
            "urls": ["{urlbase}/javacpp-shadowed-1.5.7.jar"],
            "sourceUrls": ["{urlbase}/javacpp-shadowed-1.5.7-sources.jar"],
            "license" : "GPLv2-CPE",
            "moduleName" : "com.oracle.svm.shadowed.org.bytedeco.javacpp"
        },
        "ELIDE_LLVM_C_FFM": {
            # Java FFM binding for the C API of elide-toolchain's libLLVM-C, generated by Myna from
            # elide-dev/toolchain's seam/llvm-c/llvm_c.seam. Used by the bitcode backend.
            "digest" : "sha512:11864c9780195b50d039e3bc7c477c0eeac3db597d7ddd521f4af46e1d28ef31e5271a92fa9eaa4e659695398e711e5b2f387119822cb2ac85d8886203b9aaff",
            "sourceDigest" : "sha512:0e271ff78cdfccc2816b19ae9269a766d920ac8fc360d429e1c2b09db45aea0ccab905c86f24c65226c83196beaa310bd01cf73183b78733aec587250e5346d5",
            "urlbase" : "https://github.com/elide-dev/toolchain/releases/download/v2026.12.5",
            "urls" : ["{urlbase}/llvm-c-ffm-2026.12.5.jar"],
            "sourceUrls" : ["{urlbase}/llvm-c-ffm-2026.12.5-sources.jar"],
            "license" : "Apache-2.0",
        },
        "LLVM_PLATFORM_SPECIFIC_SHADOWED": {
            "urlbase": "https://lafo.ssw.uni-linz.ac.at/pub/graal-external-deps/native-image",
            "os_arch": {
                "linux": {
                    "amd64": {
                        "digest": "sha512:5cb593fe98d73fa7e40f10d4b4fb3dcb0a86dc23248089660ea48bb2fab5bb905ca6826eac3b3a9d1abaa41567b55ca809e4466f2b03721ecc6110ab460d5ae3",
                        "urls": ["{urlbase}/llvm-shadowed-13.0.1-1.5.7_1-linux-x86_64.jar"],
                        "moduleName" : "com.oracle.svm.shadowed.org.bytedeco.llvm.linux.x86_64"
                    },
                    "aarch64": {
                        "digest": "sha512:ea31991151c21a2b74f88efa977cde4f3ff06a1501be9998b424e18a3e95d6f708fb95b1bc412050a7884a304ecb960663d5bd5265baee6a18b51d86d2d9940d",
                        "urls": ["{urlbase}/llvm-shadowed-13.0.1-1.5.7_2-linux-arm64.jar"],
                        "moduleName" : "com.oracle.svm.shadowed.org.bytedeco.llvm.linux.arm64"
                    },
                    "riscv64": {
                        "digest": "sha512:e5bd006664ffadc7ef4c90fbc783a649e3a973ae2a10e76f0b8c2dd5363822ac0b120fd8639b22adf0dd9a3fc190cefa319854bdb2175cb30d6ac76aac358d8e",
                        "urls": ["{urlbase}/llvm-shadowed-13.0.1-1.5.7-linux-riscv64.jar"],
                        "moduleName" : "com.oracle.svm.shadowed.org.bytedeco.llvm.linux.riscv64"
                    },
                    "<others>": {
                        "optional": True,
                    },
                },
                "darwin": {
                    "amd64": {
                        "digest": "sha512:e4ffea5a9f10a79b33b0981cc5e1ee84aa3200118ec4848b09c04ca882ad45fe8e30a495fcd57f829a2eb79a4e81930bfd137d12601df34b0d289d1883e471b8",
                        "urls": ["{urlbase}/llvm-shadowed-13.0.1-1.5.7_1-macosx-x86_64.jar"],
                        "moduleName" : "com.oracle.svm.shadowed.org.bytedeco.llvm.macosx.x86_64"
                    },
                    "aarch64": {
                        "digest": "sha512:c16b112ad4418e02336840fd3b87983a30dd1ddf24a45a6bac40d4ba5c471c2837c7556b014c06564aa389c094aba1030daea44181fb340eea1f352ffb111c2a",
                        "urls": ["{urlbase}/llvm-shadowed-13.0.1-1.5.7-macosx-arm64.jar"],
                    },
                },
                "<others>": {
                    "<others>": {
                        "optional": True,
                    }
                }
            },
        },
        "JAVACPP_PLATFORM_SPECIFIC_SHADOWED": {
            "urlbase": "https://lafo.ssw.uni-linz.ac.at/pub/graal-external-deps/native-image",
            "os_arch": {
                "linux": {
                    "amd64": {
                        "digest": "sha512:07b6e40e256ccd9905834c8cfad0fbd1bf351944332d15aaea309a830475c48f4ddb2133bbd4ce9c0322fd951ead097b9aac6ede4c6b798f4a71eee7e6983202",
                        "urls": ["{urlbase}/javacpp-shadowed-1.5.7_1-linux-x86_64.jar"],
                        "moduleName" : "com.oracle.svm.shadowed.org.bytedeco.javacpp.linux.x86_64"
                    },
                    "aarch64": {
                        "digest": "sha512:621799f844d327114a2a1e3aaf80ea2ac972914ae2caf53e8e9b47beb8712de3164fc3ec83b0a3e8352dcda4e2684d3253aa9bb8c1772bca6dba248cfbc2ab1e",
                        "urls": ["{urlbase}/javacpp-shadowed-1.5.7_2-linux-arm64.jar"],
                        "moduleName" : "com.oracle.svm.shadowed.org.bytedeco.javacpp.linux.arm64"
                    },
                    "riscv64": {
                        "digest": "sha512:95b1a2648ae2325fb581dfcc0d8ca86b0de5ef7471d733c6da84c739df4ce32555591b529192639086130a93bab32b771df4ee9317357101bf0b123b67af2764",
                        "urls": ["{urlbase}/javacpp-shadowed-1.5.7-linux-riscv64.jar"],
                        "moduleName" : "com.oracle.svm.shadowed.org.bytedeco.javacpp.linux.riscv64"
                    },
                    "<others>": {
                        "optional": True,
                    },
                },
                "darwin": {
                    "amd64": {
                        "digest": "sha512:5d10565ab3139fb25708a1791cdbcaa0ad24ef03cdce15902f4ad1e1c4dd7e326d7232a3a08332c60bd66c0e1c9e45261080ddf51dda49bbf4ebb2f36f0b1d87",
                        "urls": ["{urlbase}/javacpp-shadowed-1.5.7_1-macosx-x86_64.jar"],
                        "moduleName" : "com.oracle.svm.shadowed.org.bytedeco.javacpp.macosx.x86_64"
                    },
                    "aarch64": {
                        "digest": "sha512:7c8631137616f4a29d4a692a99673c551137b0ff2f251909a2ab6468484accbc8f1ccfa6ead2c30b0c425f824b37d68e0a350ac23882f9fcc75d9ed7dd4b08a6",
                        "urls": ["{urlbase}/javacpp-shadowed-1.5.7-macosx-arm64.jar"],
                    },
                },
                "<others>": {
                    "<others>": {
                        "optional": True,
                    }
                }
            },
        },
        "LLVM_LLD_STANDALONE": {
            "license" : "Apache-2.0-LLVM",
            "version" : "22.1.8-4-g1d96596a53-bg6891668b1e",
            "host" : "https://lafo.ssw.uni-linz.ac.at/pub/llvm",
            "os_arch": {
                "darwin": {
                    "aarch64": {
                        "urls" : ["{host}/llvm-lldonly-{version}-darwin-aarch64.tar.gz"],
                        "digest" : "sha512:c0ab25d5b090dc1a83105751d9cb447720443925523b793c0547fe20404ac45d9355f9b971f73c6cf5ee73ec401b6a07be0be597183d197b3750dd331c70e64f",
                    },
                    "<others>": {
                        "optional": True,
                    },
                },
                "<others>": {
                    "<others>": {
                        "optional": True,
                    }
                }
            }
        },
        "SVM_TEST_RESOURCE_WITH_SPACE": {
            # This jar only contains a resource with a space in its path.
            # We cannot have folder with spaces in the source tree, as it
            # does not work well with certain build tools, for example
            # make. [GR-50375]
            "path": "mx.substratevm/jar-with-space-in-resource-dir.jar",
            "digest": "sha512:270bffd158c92b04b16db147f4ef336dcb4d830bf3503cc25be1227b351597a3254544b3c4a5183dcc53f2f3ab10b282722dbf7f1b5e9d9a2741878a7057eb40",
        },

        "CAPNPROTO_RUNTIME": {
            "digest" : "sha512:94a7776511c344da60a1acdc346c133522a43c239d067d0d5d86c21291e0252a19bd4fa74e4b1d3a93e75dadd41af6557a5d118a1584e39d34c092485ce065b2",
            "sourceDigest" : "sha512:a458654e16c4a723508130dfd33d2d410a1d346949fc2f8203b3188f78c01c1850b334394f654536652f9ea6d73b8ce0d308d46f877a944208c3a248249fba77",
            "maven" : {
                "groupId" : "org.capnproto",
                "artifactId" : "runtime",
                "version" : "0.1.16",
            },
        },
        "ZSTD_JNI": {
            "digest" : "sha512:1bff194019dbe663dac2292cabc735c83619a923f64127f4b55e066e8594d8cc58cebbbe53476d08f0580b823d32486bb111707461d3ee62fa557a23c6acf270",
            "maven" : {
                "groupId" : "com.github.luben",
                "artifactId" : "zstd-jni",
                "version" : "1.5.7-23",
            },
            "moduleName" : "com.github.luben.zstd_jni",
        },
        # Upstream release archive; the digest matches the release's zstd-<version>.tar.gz.sha256.
        # com.oracle.svm.native.libzstd builds its decoder from it, and its LICENSE file applies.
        "ZSTD_SOURCES": {
            "resource": True,
            "version": "1.5.7",
            "urls": ["https://github.com/facebook/zstd/releases/download/v{version}/zstd-{version}.tar.gz"],
            "digest": "sha256:eb33e51f49a15e023950cd7825ca74a4a2b43db8354825ac24fc1b7ee09e6fa3",
        },
    },

    "projects": {
        "com.oracle.svm.util": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "sdk:NATIVEIMAGE",
                "sdk:NATIVEIMAGE_LIBGRAAL",
                "compiler:GRAAL",
                "compiler:VMACCESS",
                "SVM_SHARED",
            ],
            "requiresConcealed" : {
                "java.base" : [
                    "jdk.internal.loader",
                    "jdk.internal.module"
                ],
                "jdk.internal.vm.ci": [
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                    "jdk.vm.ci.code",
                    "jdk.vm.ci.runtime"
                ]
            },
            "javaCompliance" : "21+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
            ],
            "checkstyle": "com.oracle.svm.core",
            "workingSets": "SVM",
            "jacoco" : "include",
        },

        "com.oracle.svm.sdk": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "sdk:NATIVEIMAGE",
                "sdk:NATIVEIMAGE_LIBGRAAL",
                "compiler:GRAAL",
                "compiler:VMACCESS",
            ],
            "requiresConcealed" : {
                "jdk.internal.vm.ci" : [
                    "jdk.vm.ci.meta",
                ]
            },
            "javaCompliance" : "21+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
            ],
            "checkstyle": "com.oracle.svm.core",
            "workingSets": "SVM",
            "jacoco" : "include",
        },

        "com.oracle.svm.common": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "sdk:NATIVEIMAGE",
                "sdk:NATIVEIMAGE_LIBGRAAL",
                "compiler:GRAAL",
                "compiler:VMACCESS",
                "SVM_SHARED",
            ],
            "requiresConcealed" : {
                "jdk.internal.vm.ci" : [
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                ]
            },
            "javaCompliance" : "21+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
            ],
            "checkstyle": "com.oracle.svm.core",
            "workingSets": "SVM",
            "jacoco" : "include",
        },

        # Shade Cap'n Proto Runtime
        "com.oracle.svm.shaded.org.capnproto": {
            "subDir" : "src",
            "sourceDirs" : ["src"],
            "javaCompliance" : "17+",
            "shadedDependencies" : [
                "CAPNPROTO_RUNTIME",
            ],
            "class" : "ShadedLibraryProject",
            "shade" : {
                "packages" : {
                    "org.capnproto" : "com.oracle.svm.shaded.org.capnproto",
                },
                "exclude" : [
                    "META-INF/MANIFEST.MF",
                    "**/package.html",
                ],
            },
            "description" : "Capn Proto Runtime library shaded for Native Image.",
            "forceJavac" : "true",
            "javac.lint.overrides" : "none",
            "jacoco" : "exclude",
            "graalCompilerSourceEdition": "ignore",
        },

        "com.oracle.svm.processor" : {
            "subDir" : "src",
            "sourceDirs" : ["src"],
            "dependencies" : [
                "compiler:GRAAL_PROCESSOR"
            ],
            "requires" : [
                "java.compiler", # javax.annotation.processing.*
                "jdk.compiler", # com.sun.source.util.*
            ],
            "javaCompliance" : "21+",
            "checkstyle" : "com.oracle.svm.core",
            "workingSets" : "SVM",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.core": {
            "subDir": "src",
            "sourceDirs": [
                "src",
                "headers",
            ],
            "dependencies": [
                "com.oracle.objectfile",
                "SVM_CONFIGURE",
                "SVM_GUEST_STAGING",
                "SVM_SHARED",
                "SVM_JVMCI_SHARED",
            ],
            "requires" : [
                "java.compiler",
                "jdk.jfr",
                "jdk.management",
                "jdk.zipfs",
                "java.instrument",
            ],
            "requiresConcealed" : {
                "java.base" : [
                    "com.sun.crypto.provider",
                    "sun.invoke.util",
                    "sun.net",
                    "sun.net.www",
                    "sun.net.www.protocol.file",
                    "sun.net.www.protocol.ftp",
                    "sun.net.www.protocol.http",
                    "sun.net.www.protocol.https",
                    "sun.net.www.protocol.jar",
                    "sun.net.www.protocol.jmod",
                    "sun.net.www.protocol.jrt",
                    "sun.net.www.protocol.mailto",
                    "sun.nio.ch",
                    "sun.reflect.annotation",
                    "sun.reflect.generics.factory",
                    "sun.reflect.generics.reflectiveObjects",
                    "sun.reflect.generics.repository",
                    "sun.reflect.generics.tree",
                    "sun.security.jca",
                    "sun.security.provider",
                    "sun.security.rsa",
                    "sun.security.ssl",
                    "sun.security.util",
                    "sun.text.spi",
                    "sun.util",
                    "sun.util.locale",
                    "sun.util.calendar",
                    "sun.util.locale.provider",
                    "sun.util.resources",
                    "jdk.internal.foreign",
                    "jdk.internal.access",
                    "jdk.internal.event",
                    "jdk.internal.loader",
                    "jdk.internal.logger",
                    "jdk.internal.misc",
                    "jdk.internal.module",
                    "jdk.internal.perf",
                    "jdk.internal.platform",
                    "jdk.internal.ref",
                    "jdk.internal.reflect",
                    "jdk.internal.vm",
                    "jdk.internal.vm.annotation",
                    "jdk.internal.util",
                ],
                "java.management": [
                    "com.sun.jmx.mbeanserver",
                    "sun.management",
                ],
                "jdk.management": [
                    "com.sun.management.internal"
                ],
                "jdk.jfr": [
                    "jdk.jfr.events",
                    "jdk.jfr.internal",
                    "jdk.jfr.internal.event",
                    "jdk.jfr.internal.jfc",
                    "jdk.jfr.internal.settings",
                    "jdk.jfr.internal.tracing",
                ],
                "jdk.internal.vm.ci": [
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                    "jdk.vm.ci.code",
                    "jdk.vm.ci.aarch64",
                    "jdk.vm.ci.amd64",
                    "jdk.vm.ci.code.site",
                    "jdk.vm.ci.code.stack",
                    "jdk.vm.ci.common",
                    "jdk.vm.ci.riscv64",
                    "jdk.vm.ci.runtime",
                    "jdk.vm.ci.services"
                ],
            },
            "javaCompliance" : "24+",
            "checkstyleVersion" : "10.21.0",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.core.auximage": {
            "subDir": "src",
            "sourceDirs": [
                "src",
            ],
            "dependencies": [
                "com.oracle.svm.core.genscavenge",
            ],
            "requiresConcealed" : {
                "jdk.internal.vm.ci" : [
                    "jdk.vm.ci.code",
                    "jdk.vm.ci.meta",
                ],
            },
            "checkstyle": "com.oracle.svm.core",
            "javaCompliance" : "24+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.core.genscavenge": {
            "subDir": "src",
            "sourceDirs": [
                "src",
            ],
            "dependencies": [
                "com.oracle.svm.core",
            ],
            "requires" : [
                "jdk.management",
            ],
            "requiresConcealed" : {
                "java.base": [
                    "jdk.internal.misc",
                    "sun.nio.ch",
                ],
                "java.management": [
                    "sun.management",
                ],
                "jdk.internal.vm.ci" : [
                    "jdk.vm.ci.code",
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                ],
            },
            "checkstyle": "com.oracle.svm.core",
            "javaCompliance" : "24+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.core.g1": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "com.oracle.svm.core.windows",
                "OBJECTFILE",
                "com.oracle.svm.core.posix",
            ],
            "requires" : [
                "jdk.management",
            ],
            "requiresConcealed" : {
                "jdk.internal.vm.ci" : [
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                    "jdk.vm.ci.code",
                ],
            },
            "checkstyle": "com.oracle.svm.core",
            "javaCompliance" : "24+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "workingSets" : "SVM",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.core.graal.amd64": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "com.oracle.svm.core.genscavenge",
            ],
            "requiresConcealed" : {
                "jdk.internal.vm.ci" : [
                    "jdk.vm.ci.code.site",
                    "jdk.vm.ci.amd64",
                    "jdk.vm.ci.code",
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                ],
            },
            "checkstyle": "com.oracle.svm.core",
            "javaCompliance" : "24+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco" : "exclude",
        },
        "com.oracle.svm.core.graal.aarch64": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "com.oracle.svm.core",
            ],
            "requiresConcealed" : {
                "jdk.internal.vm.ci" : [
                    "jdk.vm.ci.code.site",
                    "jdk.vm.ci.aarch64",
                    "jdk.vm.ci.code",
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                ],
            },
            "checkstyle": "com.oracle.svm.core",
            "javaCompliance" : "24+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco" : "exclude",
        },
        "com.oracle.svm.core.graal.riscv64": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "com.oracle.svm.core",
            ],
            "requiresConcealed" : {
                "jdk.internal.vm.ci" : [
                    "jdk.vm.ci.code.site",
                    "jdk.vm.ci.code",
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                    "jdk.vm.ci.riscv64"
                ],
            },
            "checkstyle": "com.oracle.svm.core",
            "javaCompliance" : "24+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "workingSets": "SVM",
        },
        "com.oracle.svm.core.graal.bitcode": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "com.oracle.svm.core.graal.llvm",
                "ELIDE_LLVM_C_FFM",
            ],
            "requiresConcealed" : {
                "java.base" : [
                    "jdk.internal.misc",
                ],
                "jdk.internal.vm.ci" : [
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                    "jdk.vm.ci.code",
                    "jdk.vm.ci.code.site",
                ],
            },
            "checkstyle": "com.oracle.svm.core",
            "javaCompliance" : "24+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco" : "exclude",
        },
        "com.oracle.svm.core.graal.llvm": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "com.oracle.svm.hosted",
                "LLVM_WRAPPER_SHADOWED",
            ],
            "requiresConcealed" : {
                "java.base" : [
                    "jdk.internal.misc",
                ],
                "jdk.internal.vm.ci" : [
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                    "jdk.vm.ci.code",
                    "jdk.vm.ci.code.site",
                ],
            },
            "checkstyle": "com.oracle.svm.core",
            "javaCompliance" : "24+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.core.posix": {
            "type": "MynaJavaProject",
            "mynaPackage": "com.oracle.svm.core.posix.cosmo.headers",
            "buildDependencies": ["SVM_MYNA", "SVM_MYNA_JSPECIFY"],
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "com.oracle.svm.hosted",
                "com.oracle.svm.core.graal.aarch64",
                "com.oracle.svm.core.graal.riscv64",
                # GR-73521: Remove once PosixPlatformThreads moves to guest-owned code.
                "SVM_GUEST_STAGING",
            ],
            "requiresConcealed" : {
                "java.base" : [
                    "jdk.internal.misc",
                ],
                "jdk.internal.vm.ci" : [
                    "jdk.vm.ci.code",
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                    "jdk.vm.ci.aarch64",
                    "jdk.vm.ci.amd64",
                    "jdk.vm.ci.riscv64"
                ],
            },
            "checkstyle": "com.oracle.svm.core",
            "javaCompliance" : "24+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.core.windows": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "com.oracle.svm.hosted",
                "SVM_GUEST_STAGING",
            ],
            "requiresConcealed" : {
                "jdk.internal.vm.ci" : [
                    "jdk.vm.ci.code",
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                    "jdk.vm.ci.amd64"
                ],
            },
            "checkstyle": "com.oracle.svm.core",
            "javaCompliance" : "24+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco" : "exclude",
        },

        "com.oracle.graal.pointsto": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "com.oracle.svm.common",
                "com.oracle.svm.sdk",
                "com.oracle.svm.util",
            ],
            "requires" : [
                "jdk.internal.vm.ci"
            ],
            "requiresConcealed" : {
                "java.base" : [
                    "jdk.internal.misc"
                ],
                "jdk.internal.vm.ci" : [
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                    "jdk.vm.ci.code",
                    "jdk.vm.ci.common",
                    "jdk.vm.ci.runtime"
                ]
            },
            "checkstyle": "com.oracle.svm.core",
            "javaCompliance" : "21+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco" : "include",
        },

        "com.oracle.graal.pointsto.standalone": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "com.oracle.graal.pointsto",
            ],
            "requiresConcealed" : {
                "java.base" : [
                    "jdk.internal.misc"
                ],
                "jdk.internal.vm.ci" : [
                    "jdk.vm.ci.code",
                    "jdk.vm.ci.amd64",
                    "jdk.vm.ci.hotspot",
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation"
                ]
            },
            "checkstyle": "com.oracle.svm.core",
            "javaCompliance" : "21+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco" : "exclude",
        },

        "com.oracle.graal.pointsto.standalone.test": {
            "description": "Tests for the standalone points-to analysis, run with mx standalone-pointsto-unittest.",
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "com.oracle.graal.pointsto.standalone.test.classes",
                "mx:JUNIT_TOOL",
                "sdk:NATIVEIMAGE",
                "STANDALONE_POINTSTO",
                # Dependency required by GuestElements:
                "SVM_GUEST_STAGING",
            ],
            "requires": [
                "jdk.unsupported",
                "java.compiler",
            ],
            "requiresConcealed": {
                "jdk.internal.vm.ci": [
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                ]
            },
            "checkstyle": "com.oracle.svm.test",
            "workingSets": "SVM",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
            ],
            "javaCompliance" : "21+",
            "jacoco" : "exclude",
        },

        "com.oracle.graal.pointsto.standalone.test.classes": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "compiler:GRAAL",
            ],
            "checkstyle": "com.oracle.svm.test",
            "workingSets": "SVM,Test",
            "annotationProcessors": [],
            "javaCompliance" : "21+",
            "testProject": True,
            "jacoco" : "exclude",
        },

        "com.oracle.graal.reachability": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "com.oracle.graal.pointsto",
            ],
            "requiresConcealed": {
                "jdk.internal.vm.ci": [
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                    "jdk.vm.ci.code",
                ]
            },
            "checkstyle": "com.oracle.svm.core",
            "javaCompliance" : "21+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco" : "exclude", # experimental code not used in production
        },

        "com.oracle.svm.hosted": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "com.oracle.graal.reachability",
                "com.oracle.svm.core.graal.amd64",
                "com.oracle.svm.shaded.org.capnproto",
                "SVM_CONFIGURE",
            ],
            "requires" : [
                "jdk.jfr",
                "jdk.management",
                "java.instrument",
            ],
            "requiresConcealed" : {
                "java.base" : [
                    "jdk.internal",
                    "jdk.internal.access",
                    "jdk.internal.event",
                    "jdk.internal.loader",
                    "jdk.internal.misc",
                    "jdk.internal.vm",
                    "jdk.internal.vm.annotation",
                    "jdk.internal.foreign",
                    "sun.net.www",
                    "sun.reflect.annotation",
                    "sun.security.jca",
                    "sun.security.provider",
                    "sun.security.x509",
                    "sun.util.locale.provider",
                    "sun.util.resources",
                    "jdk.internal.module",
                    "sun.text.spi",
                    "jdk.internal.reflect",
                    "sun.nio.ch",
                    "sun.util.cldr",
                    "sun.util.locale",
                    "sun.util.spi",
                    "sun.invoke.util",
                ],
                "java.management": [
                    "com.sun.jmx.mbeanserver", # Needed for javadoc links (MXBeanIntrospector,DefaultMXBeanMappingFactory, MXBeanProxy)
                    "sun.management", # Needed for javadoc links (MappedMXBeanType)
                ],
                "jdk.internal.vm.ci" : [
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                    "jdk.vm.ci.code",
                    "jdk.vm.ci.code.site",
                    "jdk.vm.ci.hotspot",
                    "jdk.vm.ci.runtime",
                    "jdk.vm.ci.aarch64",
                    "jdk.vm.ci.amd64",
                    "jdk.vm.ci.common",
                    "jdk.vm.ci.riscv64"
                ],
                "jdk.management": [
                    "com.sun.management.internal"
                ],
                "jdk.jfr": [
                    "jdk.jfr.internal",
                    "jdk.jfr.internal.event",
                    "jdk.jfr.internal.jfc",
                ],
            },
            "javaCompliance" : "24+",
            "checkstyleVersion": "10.21.0",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco" : "include",
            "jacocoExcludePackage": [
                "com.oracle.svm.hosted.dashboard",
            ],
        },

        "com.oracle.svm.core.foreign": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "com.oracle.svm.core"
            ],
            "requiresConcealed": {
                "java.base": [
                    "jdk.internal.misc",
                    "jdk.internal.util",
                    "jdk.internal.access.foreign",
                    "jdk.internal.vm.vector",
                    "jdk.internal.foreign",
                    "jdk.internal.foreign.abi",
                    "jdk.internal.foreign.abi.x64",
                    "jdk.internal.foreign.abi.x64.sysv",
                    "jdk.internal.foreign.abi.x64.windows",
                    "jdk.internal.foreign.abi.aarch64",
                    "jdk.internal.foreign.abi.aarch64.macos",
                    "jdk.internal.foreign.abi.aarch64.linux",
                    "jdk.internal.foreign.layout",
                    "jdk.internal.loader",
                    "jdk.internal.reflect",
                    "jdk.internal.vm.annotation",
                ],
                "jdk.internal.vm.ci" : [
                    "jdk.vm.ci.aarch64",
                    "jdk.vm.ci.amd64",
                    "jdk.vm.ci.code",
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation"
                ],
            },
            "javaCompliance" : "24+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "checkstyle": "com.oracle.svm.core",
            "workingSets": "SVM",
            # disable coverage as long it cannot run on JDK latest [GR-59586]
            "jacoco" : "exclude",
        },

        "com.oracle.svm.hosted.foreign": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "com.oracle.svm.hosted",
                "com.oracle.svm.graal",
                "com.oracle.svm.configure",
                "com.oracle.svm.core.foreign"
            ],
            "distDependencies": [
                "SVM_CONFIGURE"
            ],
            "requiresConcealed": {
                "java.base": [
                    "jdk.internal.misc",
                    "jdk.internal.util",
                    "jdk.internal.foreign",
                    "jdk.internal.foreign.abi",
                    "jdk.internal.foreign.abi.x64.windows",
                    "jdk.internal.foreign.abi.x64.sysv",
                    "jdk.internal.foreign.abi.aarch64",
                    "jdk.internal.foreign.abi.aarch64.macos",
                    "jdk.internal.foreign.abi.aarch64.linux",
                    "jdk.internal.foreign.layout",
                ],
                "jdk.internal.vm.ci" : [
                    "jdk.vm.ci.aarch64",
                    "jdk.vm.ci.code",
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                    "jdk.vm.ci.amd64",
                ],
            },
            "javaCompliance" : "24+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "checkstyle": "com.oracle.svm.hosted",
            "workingSets": "SVM",
            # disable coverage as long it cannot run on JDK latest [GR-59586]
            "jacoco" : "exclude",
        },

        # Native libraries below explicitly set _FORTIFY_SOURCE to 0. This constant controls how glibc handles some
        # functions that can cause a stack overflow like snprintf. If set to 1 or 2, it causes glibc to use internal
        # functions with extra checking that are not available in all libc implementations. Different distros use
        # different defaults for this constant (e.g., gcc on Ubuntu 18.04 sets it to 2), so we set it to 0 here.
        # On linux-amd64, the native libraries that images link are compiled with -fcf-protection=return. It marks the
        # objects as compatible with CET shadow stacks (GNU property "x86 feature: SHSTK"), which -H:CFI=HW images
        # require from every linked object (elide-dev/graal#337). The code contains nothing that conflicts with a shadow
        # stack, so the flag only changes the marking.
        "com.oracle.svm.native.libchelper": {
            "subDir": "src",
            "native": "static_lib",
            "multitarget": {
                "libc": ["glibc", "musl", "default", "cosmo"],
                # "svm-lto" exists only when SVM_LTO_CC is set, see mx_substratevm.py.
                "compiler": ["svm-lto", "host", "*"],
            },
            "os_arch": {
                "solaris": {
                    "<others>": {
                        "ignore": "solaris is not supported",
                    },
                },
                "windows": {
                    "<others>": {
                        "cflags": ["-Zi", "-O2", "-D_LITTLE_ENDIAN"],
                    },
                },
                "linux": {
                    "amd64": {
                        "cflags": ["-g", "-gdwarf-5", "-fPIC", "-O2", "-D_LITTLE_ENDIAN", "-ffunction-sections", "-fdata-sections", "-fvisibility=hidden", "-D_FORTIFY_SOURCE=0",
                                   "-fcf-protection=return"],
                    },
                    "<others>": {
                        "cflags": ["-g", "-gdwarf-5", "-fPIC", "-O2", "-D_LITTLE_ENDIAN", "-ffunction-sections", "-fdata-sections", "-fvisibility=hidden", "-D_FORTIFY_SOURCE=0"],
                    },
                },
                "<others>": {
                    "<others>": {
                        "cflags": ["-g", "-gdwarf-5", "-fPIC", "-O2", "-D_LITTLE_ENDIAN", "-ffunction-sections", "-fdata-sections", "-fvisibility=hidden", "-D_FORTIFY_SOURCE=0"],
                    },
                },
            },
            "jacoco" : "exclude",
        },

        "com.oracle.svm.native.libzstd": {
            "class": "ZstdDecoderProject",
            "subDir": "src",
            "native": "static_lib",
            "deliverable": "zstd",
            "description": "Decoder-only build of zstd (BSD), linked statically into images that inflate compressed image-heap blobs at run time.",
            "dependencies": ["ZSTD_SOURCES"],
            # Compiled from the extracted ZSTD_SOURCES archive, relative to sourceRoot.
            "sourceRoot": "zstd-{version}/lib",
            "sourceFiles": [
                "common/debug.c",
                "common/entropy_common.c",
                "common/error_private.c",
                "common/fse_decompress.c",
                "common/xxhash.c",
                "common/zstd_common.c",
                "decompress/huf_decompress.c",
                "decompress/zstd_ddict.c",
                "decompress/zstd_decompress.c",
                "decompress/zstd_decompress_block.c",
            ],
            "includeDirs": [".", "common", "decompress"],
            "multitarget": {
                "libc": ["glibc", "musl", "default", "cosmo"],
                "compiler": ["svm-lto", "host", "*"],
            },
            "os_arch": {
                "solaris": {
                    "<others>": {
                        "ignore": "solaris is not supported",
                    },
                },
                "windows": {
                    "<others>": {
                        "cflags": ["-O2", "-DZSTD_DISABLE_ASM", "-DZSTD_LEGACY_SUPPORT=0", "-DZSTD_NO_TRACE", "-DXXH_NAMESPACE=ZSTD_", "-DZSTD_STATIC_LINKING_ONLY"],
                    },
                },
                "linux": {
                    "amd64": {
                        "cflags": ["-g", "-gdwarf-5", "-fPIC", "-O3", "-ffunction-sections", "-fdata-sections", "-fvisibility=hidden", "-D_FORTIFY_SOURCE=0",
                                   "-DZSTD_DISABLE_ASM", "-DZSTD_LEGACY_SUPPORT=0", "-DZSTD_NO_TRACE", "-DXXH_NAMESPACE=ZSTD_", "-DZSTD_STATIC_LINKING_ONLY", "-DZSTDLIB_VISIBILITY=", "-DZSTDERRORLIB_VISIBILITY=",
                                   "-fcf-protection=return"],
                    },
                    "<others>": {
                        "cflags": ["-g", "-gdwarf-5", "-fPIC", "-O3", "-ffunction-sections", "-fdata-sections", "-fvisibility=hidden", "-D_FORTIFY_SOURCE=0",
                                   "-DZSTD_DISABLE_ASM", "-DZSTD_LEGACY_SUPPORT=0", "-DZSTD_NO_TRACE", "-DXXH_NAMESPACE=ZSTD_", "-DZSTD_STATIC_LINKING_ONLY", "-DZSTDLIB_VISIBILITY=", "-DZSTDERRORLIB_VISIBILITY="],
                    },
                },
                "<others>": {
                    "<others>": {
                        "cflags": ["-g", "-gdwarf-5", "-fPIC", "-O3", "-ffunction-sections", "-fdata-sections", "-fvisibility=hidden", "-D_FORTIFY_SOURCE=0",
                                   "-DZSTD_DISABLE_ASM", "-DZSTD_LEGACY_SUPPORT=0", "-DZSTD_NO_TRACE", "-DXXH_NAMESPACE=ZSTD_", "-DZSTD_STATIC_LINKING_ONLY", "-DZSTDLIB_VISIBILITY=", "-DZSTDERRORLIB_VISIBILITY="],
                    },
                },
            },
            "jacoco" : "exclude",
        },

        "com.oracle.svm.native.reporterchelper": {
            "subDir": "src",
            "native": "shared_lib",
            "deliverable": "reporterchelper",
            "platformDependent": True,
            "use_jdk_headers": True,
            "os_arch": {
                "windows": {
                    "<others>": {
                        "cflags": ["-g", "-O2", "-Wall"]
                    }
                },
                "<others>": {
                    "<others>": {
                        "cflags": ["-g", "-O2", "-Wall", "-Werror"],
                    },
                },
            },
            "jacoco" : "exclude",
        },

        "com.oracle.svm.native.darwin": {
            "subDir": "src",
            "native": "static_lib",
            "os_arch": {
                "darwin": {
                    "<others>": {
                        "cflags": ["-ObjC", "-fPIC", "-O1", "-D_LITTLE_ENDIAN", "-ffunction-sections", "-fdata-sections", "-fvisibility=hidden", "-D_FORTIFY_SOURCE=0"],
                    },
                },
                "<others>": {
                    "<others>": {
                        "ignore": "only needed on darwin",
                    },
                },
            },
            "jacoco" : "exclude",
        },

        "com.oracle.svm.native.jvm.posix": {
            "subDir": "src",
            "native": "static_lib",
            "deliverable" : "jvm",
            "use_jdk_headers" : True,
            "multitarget": {
                "libc": ["glibc", "musl", "default", "cosmo"],
                # "svm-lto" exists only when SVM_LTO_CC is set, see mx_substratevm.py.
                "compiler": ["svm-lto", "host", "*"],
            },
            "os_arch" : {
                "darwin": {
                    "<others>": {
                        "cflags": ["-g", "-fPIC", "-O2", "-ffunction-sections", "-fdata-sections", "-fvisibility=hidden"],
                    },
                },
                "linux": {
                    "amd64": {
                        "cflags": ["-g", "-gdwarf-5", "-fPIC", "-O2", "-ffunction-sections", "-fdata-sections", "-fvisibility=hidden", "-D_FORTIFY_SOURCE=0", "-D_GNU_SOURCE",
                                   "-fcf-protection=return"],
                    },
                    "<others>": {
                        "cflags": ["-g", "-gdwarf-5", "-fPIC", "-O2", "-ffunction-sections", "-fdata-sections", "-fvisibility=hidden", "-D_FORTIFY_SOURCE=0", "-D_GNU_SOURCE"],
                    },
                },
                "<others>": {
                    "<others>": {
                        "ignore": "only darwin and linux are supported",
                    },
                },
            },
            "dependencies": [
                "svm-jvmfuncs-fallback-builder",
            ],
            "jacoco" : "exclude",
        },

        "com.oracle.svm.native.jvm.windows": {
            "subDir": "src",
            "native": "static_lib",
            "deliverable" : "jvm",
            "use_jdk_headers" : True,
            "os_arch" : {
                "windows": {
                    "amd64" : {
                        "cflags": ["-MD", "-Zi", "-O2", "-DJNIEXPORT="],
                    },
                },
                "<others>": {
                    "<others>": {
                        "ignore": "only windows is supported",
                    },
                },
            },
            "dependencies": [
                "svm-jvmfuncs-fallback-builder",
            ],
            "jacoco" : "exclude",
        },

        "com.oracle.svm.native.libcontainer": {
            "subDir": "src",
            "native": "static_lib",
            "multitarget": {
                "libc": ["glibc", "musl", "default", "cosmo"],
                # "svm-lto" exists only when SVM_LTO_CC is set, see mx_substratevm.py.
                "compiler": ["svm-lto", "host", "*"],
            },
            "deliverable" : "svm_container",
            "os_arch": {
                "linux": {
                    "amd64": {
                        "cflags": ["-O2", "-fno-rtti", "-fno-exceptions", "-fvisibility=hidden", "-fPIC",
                                   # defines
                                   "-DNATIVE_IMAGE", "-DLINUX", "-DINCLUDE_SUFFIX_COMPILER=_gcc",
                                   # uncomment to enable debugging
                                   # Note: -O0 might run into linker error because it does not purge unused symbols,
                                   # e.g., '__cxa_pure_virtual'. -O1 or higher avoids the problem.
                                   # "-DASSERT", "-DPRINT_WARNINGS", "-g", "-O1", "-DLOG_LEVEL=6",
                                   # include dirs
                                   "-I<path:com.oracle.svm.native.libcontainer>/src/java.base/share/native/include",
                                   "-I<path:com.oracle.svm.native.libcontainer>/src/java.base/unix/native/include",
                                   "-I<path:com.oracle.svm.native.libcontainer>/src/hotspot",
                                   "-I<path:com.oracle.svm.native.libcontainer>/src/hotspot/share",
                                   "-I<path:com.oracle.svm.native.libcontainer>/src/hotspot/os/linux",
                                   "-I<path:com.oracle.svm.native.libcontainer>/src/hotspot/os/posix",
                                   "-I<path:com.oracle.svm.native.libcontainer>/src/hotspot/os/posix/include",
                                   "-I<path:com.oracle.svm.native.libcontainer>/src/svm",
                                   "-I<path:com.oracle.svm.native.libcontainer>/src/svm/share",
                                   # HotSpot standard flags
                                   # See https://github.com/openjdk/jdk/blob/master/make/autoconf/flags-cflags.m4
                                   # C++ standard
                                   "-std=c++14",
                                   # Always enable optional macros
                                   "-D__STDC_FORMAT_MACROS", "-D__STDC_LIMIT_MACROS", "-D__STDC_CONSTANT_MACROS",
                                   "-fcf-protection=return",
                        ],
                        "ldflags": ["-Wl,-z,noexecstack"],
                    },
                    "<others>": {
                        "cflags": ["-O2", "-fno-rtti", "-fno-exceptions", "-fvisibility=hidden", "-fPIC",
                                   # defines
                                   "-DNATIVE_IMAGE", "-DLINUX", "-DINCLUDE_SUFFIX_COMPILER=_gcc",
                                   # uncomment to enable debugging
                                   # Note: -O0 might run into linker error because it does not purge unused symbols,
                                   # e.g., '__cxa_pure_virtual'. -O1 or higher avoids the problem.
                                   # "-DASSERT", "-DPRINT_WARNINGS", "-g", "-O1", "-DLOG_LEVEL=6",
                                   # include dirs
                                   "-I<path:com.oracle.svm.native.libcontainer>/src/java.base/share/native/include",
                                   "-I<path:com.oracle.svm.native.libcontainer>/src/java.base/unix/native/include",
                                   "-I<path:com.oracle.svm.native.libcontainer>/src/hotspot",
                                   "-I<path:com.oracle.svm.native.libcontainer>/src/hotspot/share",
                                   "-I<path:com.oracle.svm.native.libcontainer>/src/hotspot/os/linux",
                                   "-I<path:com.oracle.svm.native.libcontainer>/src/hotspot/os/posix",
                                   "-I<path:com.oracle.svm.native.libcontainer>/src/hotspot/os/posix/include",
                                   "-I<path:com.oracle.svm.native.libcontainer>/src/svm",
                                   "-I<path:com.oracle.svm.native.libcontainer>/src/svm/share",
                                   # HotSpot standard flags
                                   # See https://github.com/openjdk/jdk/blob/master/make/autoconf/flags-cflags.m4
                                   # C++ standard
                                   "-std=c++14",
                                   # Always enable optional macros
                                   "-D__STDC_FORMAT_MACROS", "-D__STDC_LIMIT_MACROS", "-D__STDC_CONSTANT_MACROS",
                        ],
                        "ldflags": ["-Wl,-z,noexecstack"],
                    },
                },
                "<others>": {
                    "<others>": {
                        "ignore": "only needed on linux",
                    },
                },
            },
            "jacoco" : "exclude",
        },

        "svm-jvmfuncs-fallback-builder": {
            "class" : "SubstrateJvmFuncsFallbacksBuilder",
        },

        "com.oracle.svm.driver": {
            "subDir": "src",
            "sourceDirs": [
                "src",
                "resources"
            ],
            "dependencies": [
                "com.oracle.svm.hosted",
                "com.oracle.svm.driver.launcher",
            ],
            "requires" : [
                "jdk.management",
            ],
            "requiresConcealed" : {
                "java.base" : [
                    "jdk.internal.jimage",
                ],
                "jdk.jfr": [
                    "jdk.jfr.internal",
                ],
            },
            "checkstyle": "com.oracle.svm.hosted",
            "workingSets": "SVM",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "javaCompliance" : "24+",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.driver.launcher": {
            "subDir": "src",
            "sourceDirs": [
                "src",
                "resources"
            ],
            "checkstyle": "com.oracle.svm.hosted",
            "workingSets": "SVM",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "javaCompliance" : "21+",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.test.junit.hosted": {
            "description": "JUnit tests that run on HotSpot with mx unittest, including tests for the Native Image builder and driver.",
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "mx:JUNIT_TOOL",
                "SVM",
                "SVM_DRIVER",
                "SVM_CONFIGURE",
                "SVM_GUEST",
                "SVM_FOREIGN",
                "compiler:GRAAL_TEST",
            ],
            "requires": ["java.management"],
            "requiresConcealed" : {
                "java.base" : [
                    "jdk.internal.module",
                ],
                "jdk.internal.vm.ci": [
                    "jdk.vm.ci.code",
                    "jdk.vm.ci.code.site",
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                ]
            },
            "checkstyle": "com.oracle.svm.test",
            "workingSets": "SVM,Test",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "javaCompliance": "24+",
            "jacoco": "exclude",
            "testProject": True,
        },

        "com.oracle.svm.libjvm": {
            "subDir": "src",
            "sourceDirs": [
                "src",
                "resources"
            ],
            "dependencies": [
                "com.oracle.svm.core",
            ],
            "requiresConcealed" : {
                "jdk.internal.vm.ci" : [
                    "jdk.vm.ci.code.stack",
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                ],
            },
            "checkstyle": "com.oracle.svm.hosted",
            "workingSets": "SVM",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "javaCompliance" : "24+",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.junit": {
            "subDir": "src",
            "sourceDirs": [
                "src",
                "resources",
            ],
            "dependencies": [
                "SVM_SHARED",
                "mx:JUNIT_TOOL",
            ],
            "checkstyle": "com.oracle.svm.core",
            "workingSets": "SVM",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "javaCompliance" : "24+",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.test": {
            "description": "Standalone Java agent and class-initialization tests, run with mx javaagenttest and mx clinittest.",
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "mx:JUNIT",
                "sdk:NATIVEIMAGE",
                "SVM",
            ],
            "requires": [
                "java.instrument",
            ],
            "requiresConcealed": {
                "java.base": ["jdk.internal.misc"],
            },
            "checkstyle": "com.oracle.svm.test",
            "checkstyleVersion" : "10.21.0",
            "javaCompliance": "24+",
            "workingSets": "SVM,Test",
            "testProject": True,
            "jacoco": "exclude",
        },

        "com.oracle.svm.test.api": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [],
            "checkstyle": "com.oracle.svm.test",
            "javaCompliance": "24+",
            "workingSets": "SVM,Test",
            "testProject": True,
            "jacoco": "exclude",
        },

        "com.oracle.svm.test.junit.nativeimage": {
            "description": "Native Image-specific JUnit tests that run with mx native-unittest.",
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "mx:JUNIT_TOOL",
                "sdk:NATIVEIMAGE",
                "SVM",
                "SVM_TEST_API",
            ],
            "requires": [
                "java.compiler",
                "java.desktop",
                "jdk.jfr",
                "java.xml",
                "java.management",
                "jdk.management.jfr",
                "java.rmi",
                "jdk.incubator.vector",
            ],
            "requiresConcealed" : {
                "java.base" : [
                    "jdk.internal.loader",
                    "jdk.internal.misc",
                    "jdk.internal.reflect",
                    "jdk.internal.vm",
                    "sun.security.jca",
                ],
                "jdk.internal.vm.ci": [
                    "jdk.vm.ci.code",
                    "jdk.vm.ci.code.stack",
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation"
                ]
            },
            "checkstyle": "com.oracle.svm.test",
            "workingSets": "SVM",
            # warning: [incubating] using incubating module(s): jdk.incubator.vector
            "javac.lint.overrides" : "-incubating",
            "testProject": True,
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "javaCompliance" : "24+",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.truffle.test": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "mx:JUNIT",
                "SVM",
                "SVM_TEST_API",
                "truffle:TRUFFLE_API",
            ],
            "requires": [
                "jdk.incubator.vector",
            ],
            "checkstyle": "com.oracle.svm.test",
            "workingSets": "SVM",
            # warning: [incubating] using incubating module(s): jdk.incubator.vector
            "javac.lint.overrides" : "-incubating",
            "javaCompliance" : "24+",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.test.junit.shared": {
            "description": "JUnit tests that run on HotSpot with mx unittest and in Native Image with mx native-unittest.",
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "mx:JUNIT",
                "SVM",
                "SVM_CONFIGURE",
                "SVM_TEST_API",
            ],
            "requires": [
                "java.management",
            ],
            "requiresConcealed": {
                "jdk.internal.vm.ci": ["jdk.vm.ci.meta"],
            },
            "checkstyle": "com.oracle.svm.test",
            "javaCompliance": "24+",
            "workingSets": "SVM,Test",
            "testProject": True,
            "jacoco": "exclude",
        },

        "com.oracle.svm.test.junit.desktop": {
            "description": "JUnit tests for java.desktop and native library linkage. Run them with mx gate --tags java_desktop_integration.",
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "mx:JUNIT",
                "sdk:NATIVEIMAGE",
                "SVM",
                "SVM_TEST_API",
            ],
            "requires": ["java.desktop"],
            "checkstyle": "com.oracle.svm.test",
            "workingSets": "SVM,Test",
            "testProject": True,
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "javaCompliance": "24+",
            "jacoco": "exclude",
        },

        "com.oracle.svm.test.debug": {
            "description": "Standalone tests for Native Image debug information and GDB support.",
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "sdk:NATIVEIMAGE",
                "SVM",
            ],
            "requiresConcealed": {
                "jdk.internal.vm.ci": [
                    "jdk.vm.ci.code",
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                ],
            },
            "checkstyle": "com.oracle.svm.test",
            "workingSets": "SVM",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "javaCompliance": "21+",
            "jacoco": "exclude",
            "testProject": True,
        },

        "com.oracle.svm.test.debug.missing.classes": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
            ],
            "checkstyle": "com.oracle.svm.test",
            "workingSets": "SVM",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "javaCompliance": "21+",
            "jacoco": "exclude",
            "testProject": True,
        },

        "com.oracle.svm.with.space.test": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "mx:JUNIT_TOOL",
                "sdk:NATIVEIMAGE",
            ],
            "checkstyle": "com.oracle.svm.test",
            "workingSets": "SVM",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "javaCompliance" : "21+",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.configure.test": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "mx:JUNIT_TOOL",
                "sdk:NATIVEIMAGE",
                "com.oracle.svm.configure",
                "SVM_TEST_API",
            ],
            "checkstyle": "com.oracle.svm.test",
            "workingSets": "SVM",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "javaCompliance" : "24+",
            "testProject": True,
            "jacoco" : "exclude",
        },

        "com.oracle.svm.tutorial" : {
            "subDir": "src",
            "sourceDirs" : ["src"],
            "dependencies" : ["sdk:NATIVEIMAGE"],
            "checkstyle" : "com.oracle.svm.hosted",
            "javaCompliance" : "21+",
            "workingSets" : "SVM",
            "jacoco" : "exclude",
        },

        "com.oracle.objectfile" : {
            "subDir": "src",
            "sourceDirs" : ["src"],
            "dependencies" : [
                "compiler:GRAAL",
                "sdk:NATIVEIMAGE",
            ],
            "requiresConcealed" : {
                "java.base" : [
                    "jdk.internal.misc",
                    "jdk.internal.ref",
                    "sun.nio.ch",
                ],
                "jdk.internal.vm.ci" : [
                    "jdk.vm.ci.code",
                    "jdk.vm.ci.aarch64",
                    "jdk.vm.ci.amd64",
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                ],
            },
            "checkstyle" : "com.oracle.svm.hosted",
            "javaCompliance" : "21+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "workingSets" : "SVM",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.graal": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "com.oracle.svm.hosted",
            ],
            "requiresConcealed" : {
                "java.base" : [
                    "jdk.internal.misc",
                ],
                "jdk.internal.vm.ci" : [
                    "jdk.vm.ci.aarch64",
                    "jdk.vm.ci.code.site",
                    "jdk.vm.ci.runtime",
                    "jdk.vm.ci.amd64",
                    "jdk.vm.ci.code",
                    "jdk.vm.ci.code.stack",
                    "jdk.vm.ci.hotspot",
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation"
                ],
            },
            "checkstyle": "com.oracle.svm.hosted",
            "javaCompliance" : "24+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "jacoco" : "include",
            "jacocoExcludePackages": [
                "com.oracle.svm.graal.meta",
                "com.oracle.svm.graal.substitutions",
            ],
        },

        "com.oracle.svm.graalos": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "SVM_SHARED",
            ],
            "requiresConcealed": {
                "java.base": [
                    "jdk.internal.misc",
                    "jdk.internal.util",
                    "sun.nio.fs",
                ],
            },
            "javaCompliance": "24+",
            "workingSets": "graalos-support",
            "annotationProcessors": [
                "SVM_PROCESSOR",
            ],
            "checkPackagePrefix": False,
        },

        # This is a transitional project that can be referenced from both the guest module and the builder
        # module. It is intended as a staging place for code that eventually should go into the guest, but
        # is currently still referenced in the builder. Eventually, all content of this project should move
        # into `com.oracle.svm.guest`. It is important that this project only depends on content that
        # should be in the guest. In particular, there should be no dependencies on builder code.
        "com.oracle.svm.guest.staging": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "sdk:NATIVEIMAGE",
                "SVM_SHARED",
            ],
            "requiresConcealed" : {
                "java.base" : [
                    "jdk.internal.access",
                    "jdk.internal.loader",
                    "jdk.internal.module",
                    "jdk.internal.misc",
                    "jdk.internal.reflect",
                    "sun.reflect.annotation",
                    "sun.reflect.generics.factory",
                    "sun.reflect.generics.repository",
                    "jdk.internal.vm.annotation",
                    "sun.security.util",
                ],
            },
            "checkstyle": "com.oracle.svm.core",
            "javaCompliance" : "21+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco" : "exclude",
        },

        # Shared JNI C declarations retain their package for the interpreter and agents.
        "com.oracle.svm.core.jni.headers": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "com.oracle.svm.guest.staging",
                "sdk:NATIVEIMAGE",
                "SVM_SHARED",
            ],
            "checkstyle": "com.oracle.svm.core",
            "javaCompliance" : "21+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco" : "exclude",
        },

        # Keep the platform dependency boundaries even though these projects ship in the same module.
        "com.oracle.svm.guest.staging.core.posix": {
            "type": "MynaJavaProject",
            "mynaPackage": "com.oracle.svm.guest.staging.core.posix.headers",
            "buildDependencies": ["SVM_MYNA", "SVM_MYNA_JSPECIFY"],
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "com.oracle.svm.guest.staging",
                "sdk:NATIVEIMAGE",
                "SVM_SHARED",
            ],
            "checkstyle": "com.oracle.svm.core",
            "javaCompliance" : "21+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.guest.staging.core.windows": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "com.oracle.svm.guest.staging",
                "sdk:NATIVEIMAGE",
                "SVM_SHARED",
            ],
            "checkstyle": "com.oracle.svm.core",
            "javaCompliance" : "21+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.jvmci.guest.staging": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "checkstyle": "com.oracle.svm.core",
            "javaCompliance" : "21+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.shared": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "sdk:NATIVEIMAGE",
                "sdk:COLLECTIONS",
                "compiler:GRAAL_OPTIONS",
                "espresso-shared:ESPRESSO_SVM",
            ],
            "requiresConcealed" : {
                "java.base" : [
                    "jdk.internal.module",
                ],
            },
            "checkstyle": "com.oracle.svm.core",
            "javaCompliance" : "24+",
            "annotationProcessors": [
                "SVM_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.jvmci.shared": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "sdk:NATIVEIMAGE",
                "SVM_SHARED",
            ],
            "requiresConcealed" : {
                "jdk.internal.vm.ci" : [
                    "jdk.vm.ci.code",
                    "jdk.vm.ci.meta",
                ],
            },
            "checkstyle": "com.oracle.svm.core",
            "javaCompliance" : "24+",
            "annotationProcessors": [
                "SVM_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.guest": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "sdk:NATIVEIMAGE",
                "SVM_GUEST_STAGING",
                "SVM_SHARED",
            ],
            "requiresConcealed" : {
                "java.base" : [
                    "jdk.internal.misc"
                ],
            },
            "checkstyle": "com.oracle.svm.core",
            "javaCompliance" : "21+",
            "annotationProcessors": [
                "SVM_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.jvmci.guest": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "checkstyle": "com.oracle.svm.core",
            "javaCompliance" : "21+",
            "annotationProcessors": [
                "SVM_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.bench": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "sdk:NATIVEIMAGE",
            ],
            "checkstyle": "com.oracle.svm.core",
            "javaCompliance" : "21+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.truffle.checkpoint": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "com.oracle.svm.core.auximage",
                "sdk:POLYGLOT",
                "truffle:TRUFFLE_REPLAY",
            ],
            "requiresConcealed": {"java.base": ["jdk.internal.vm"]},
            "checkstyle": "com.oracle.svm.core",
            "javaCompliance": "24+",
            "workingSets": "SVM",
        },

        "com.oracle.svm.truffle": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "com.oracle.svm.core.auximage",
                "com.oracle.svm.graal",
                "truffle:TRUFFLE_API",
                "truffle:TRUFFLE_ISOLATE",
                "truffle:TRUFFLE_RUNTIME",
            ],
            "requiresConcealed" : {
                "java.base" : [
                    "jdk.internal.misc",
                ],
                "jdk.internal.vm.ci": [
                    "jdk.vm.ci.aarch64",
                    "jdk.vm.ci.amd64",
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                    "jdk.vm.ci.code",
                    "jdk.vm.ci.code.stack",
                    "jdk.vm.ci.runtime",
                ]
            },
            "checkstyle": "com.oracle.svm.hosted",
            "javaCompliance" : "24+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
                "truffle:TRUFFLE_DSL_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.truffle.nfi.none": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "javaCompliance" : "21+",
            "workingSets": "SVM",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.truffle.nfi": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "com.oracle.svm.truffle",
            ],
            "requiresConcealed": {
                "jdk.internal.vm.ci": ["jdk.vm.ci.meta"],
            },
            "checkstyle": "com.oracle.svm.hosted",
            "javaCompliance" : "24+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
                "truffle:TRUFFLE_DSL_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.truffle.nfi.posix": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "com.oracle.svm.truffle.nfi",
                "com.oracle.svm.core.posix",
            ],
            "checkstyle": "com.oracle.svm.hosted",
            "javaCompliance" : "24+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
                "truffle:TRUFFLE_DSL_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.truffle.nfi.windows": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "com.oracle.svm.truffle.nfi",
            ],
            "checkstyle": "com.oracle.svm.hosted",
            "javaCompliance" : "24+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
                "truffle:TRUFFLE_DSL_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.polyglot": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "requiresConcealed" : {
                "jdk.internal.vm.ci" : [
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                ],
            },
            "dependencies": [
                "sdk:NATIVEIMAGE"
            ],
            "checkstyle": "com.oracle.svm.core",
            "javaCompliance" : "24+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.configure": {
            "subDir": "src",
            "sourceDirs": [
                "src",
                "resources",
            ],
            "dependencies": [
                "com.oracle.svm.util",
                "compiler:GRAAL",
                "sdk:NATIVEIMAGE",
                "sdk:COLLECTIONS",
            ],
            "requiresConcealed": {
                "jdk.internal.vm.ci": [
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                ]
            },
            "checkstyle": "com.oracle.svm.hosted",
            "workingSets": "SVM",
            "annotationProcessors": [
            ],
            "javaCompliance" : "24+",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.jvmtiagentbase": {
            "subDir": "src",
            "sourceDirs": [
                "src",
            ],
            "dependencies": [
                "com.oracle.svm.core",
            ],
            "checkstyle": "com.oracle.svm.hosted",
            "workingSets": "SVM",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "javaCompliance" : "24+",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.agent": {
            "subDir": "src",
            "sourceDirs": [
                "src",
                "resources"
            ],
            "dependencies": [
                "JVMTI_AGENT_BASE",
                "com.oracle.svm.configure",
                "com.oracle.svm.driver",
            ],
            "requiresConcealed" : {
                "jdk.internal.vm.ci": [
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                ]
            },
            "checkstyle": "com.oracle.svm.hosted",
            "workingSets": "SVM",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "javaCompliance" : "24+",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.diagnosticsagent": {
            "subDir": "src",
            "sourceDirs": [
                "src",
                "resources"
            ],
            "dependencies": [
                "JVMTI_AGENT_BASE",
            ],
            "requiresConcealed" : {
                "java.base" : [
                    "jdk.internal.loader",
                ],
            },
            "checkstyle": "com.oracle.svm.hosted",
            "workingSets": "SVM",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "javaCompliance" : "24+",
            "jacoco" : "exclude",
        },

        "com.oracle.svm.truffle.tck" : {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "com.oracle.svm.hosted",
                "truffle:TRUFFLE_RUNTIME",
                "sdk:NATIVEIMAGE",
                "sdk:NATIVEBRIDGE",
            ],
            "requiresConcealed": {
                "jdk.internal.vm.ci": [
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                    "jdk.vm.ci.code",
                    "jdk.vm.ci.common",
                ]
            },
            "checkstyle" : "com.oracle.svm.hosted",
            "workingSets": "SVM",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "SVM_PROCESSOR",
            ],
            "javaCompliance" : "24+",
            "jacoco" : "exclude",
            "graalCompilerSourceEdition": "ignore",
        },

        "com.oracle.svm.interpreter.metadata": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "com.oracle.svm.core",
                "com.oracle.graal.pointsto",
            ],
            "requiresConcealed" : {
                "java.base" : [
                    "jdk.internal.misc", # Unsafe
                    "jdk.internal.vm.annotation",
                ],
                "jdk.internal.vm.ci" : [
                    "jdk.vm.ci.code",
                    "jdk.vm.ci.common",
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                ],
            },
            "checkstyle": "com.oracle.svm.interpreter",
            "javaCompliance": "24+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "substratevm:SVM_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco": "exclude",
        },

        "com.oracle.svm.interpreter": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "com.oracle.svm.interpreter.metadata",
                "com.oracle.svm.graal",
            ],
            "requires" : [
                "java.base"
            ],
            "requiresConcealed" : {
                "jdk.internal.vm.ci" : [
                    "jdk.vm.ci.amd64",
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                    "jdk.vm.ci.code",
                    "jdk.vm.ci.code.site",
                ],
                "java.base" : [
                    "jdk.internal.misc", # Unsafe
                ],
            },
            "checkstyleVersion" : "10.21.0",
            "javaCompliance": "24+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "substratevm:SVM_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco": "exclude",
        },

        "com.oracle.svm.interpreter.hosted": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "com.oracle.svm.core.graal.aarch64",
                "com.oracle.svm.interpreter",
            ],
            "requires" : [
                "java.base"
            ],
            "requiresConcealed" : {
                "jdk.internal.vm.ci" : [
                    "jdk.vm.ci.aarch64",
                    "jdk.vm.ci.amd64",
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                    "jdk.vm.ci.code",
                    "jdk.vm.ci.code.site",
                ],
                "java.base" : [
                    "jdk.internal.misc", # Unsafe
                ],
            },
            "checkstyle": "com.oracle.svm.interpreter",
            "javaCompliance": "24+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "substratevm:SVM_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco": "exclude",
        },

        "com.oracle.svm.interpreter.ristretto": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "com.oracle.svm.interpreter.hosted",
                "compiler:GRAAL",
            ],
            "requires" : [
                "java.base"
            ],
            "requiresConcealed" : {
                "jdk.internal.vm.ci" : [
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                    "jdk.vm.ci.code",
                    "jdk.vm.ci.code.site",
                ],
            },
            "checkstyle": "com.oracle.svm.interpreter",
            "javaCompliance": "24+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "substratevm:SVM_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco": "exclude",
        },

        # Common project both jdwp.server and jdwp.resident.
        "com.oracle.svm.jdwp.bridge": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "SVM_GUEST_STAGING",
                "SVM_SHARED",
            ],
            "requiresConcealed" : {
                "jdk.internal.vm.ci" : [
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                ],
            },
            "checkstyle": "com.oracle.svm.interpreter",
            "javaCompliance": "24+",
            "annotationProcessors": [
                "compiler:GRAAL_PROCESSOR",
                "substratevm:SVM_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco": "exclude",
        },

        # JDWP server, should run on HotSpot and as a shared library e.g. libsvmjdwp.so
        "com.oracle.svm.jdwp.server": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "com.oracle.svm.interpreter.metadata",
                "com.oracle.svm.jdwp.bridge",
            ],
            "requiresConcealed" : {
                "jdk.internal.vm.ci" : [
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                ],
                "java.base" : [
                    "jdk.internal.misc", # Signal
                ],
            },
            "checkstyle": "com.oracle.svm.interpreter",
            "javaCompliance": "24+",
            "annotationProcessors": [
                "substratevm:SVM_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco": "exclude",
        },

        # JDWP implementation bits that are included in the application.
        "com.oracle.svm.jdwp.resident": {
            "subDir": "src",
            "sourceDirs": ["src"],
            "dependencies": [
                "com.oracle.svm.interpreter.hosted",
                "com.oracle.svm.jdwp.bridge",
            ],
            "requiresConcealed" : {
                "jdk.internal.vm.ci" : [
                    "jdk.vm.ci.meta",
                    "jdk.vm.ci.meta.annotation",
                    "jdk.vm.ci.code",
                ],
                "java.base" : [
                    "jdk.internal.misc", # Signal
                ],
            },
            "checkstyle": "com.oracle.svm.interpreter",
            "javaCompliance": "24+",
            "annotationProcessors": [
                "substratevm:SVM_PROCESSOR",
            ],
            "workingSets": "SVM",
            "jacoco": "exclude",
        },
    },

    "distributions": {
        #
        # External Distributions
        #
        "SVM_PROCESSOR" : {
            "subDir": "src",
            "dependencies" : [
                "com.oracle.svm.processor",
             ],
            "distDependencies": [
                "compiler:GRAAL_PROCESSOR",
            ],
            "maven": False,
        },

        "SVM": {
            "subDir": "src",
            "description" : "SubstrateVM image builder components",
            "dependencies": [
                "com.oracle.svm.graal",
                "com.oracle.svm.hosted",
                "com.oracle.svm.core",
                "com.oracle.svm.core.graal.amd64",
                "com.oracle.svm.core.graal.aarch64",
                "com.oracle.svm.core.graal.riscv64",
                "com.oracle.svm.core.posix",
                "com.oracle.svm.core.windows",
                "com.oracle.svm.core.auximage",
                "com.oracle.svm.core.genscavenge",
                "com.oracle.svm.core.g1",
                "com.oracle.svm.jdwp.resident",
                "com.oracle.svm.interpreter.ristretto",
            ],
            "distDependencies": [
                "sdk:NATIVEIMAGE",
                "OBJECTFILE",
                "POINTSTO",
                "SVM_CAPNPROTO_RUNTIME",
                "compiler:GRAAL",
                "NATIVE_IMAGE_BASE",
                "SVM_CONFIGURE",
                "SVM_GUEST_STAGING",
                "SVM_SHARED",
                "SVM_JVMCI_GUEST_STAGING",
                "SVM_JVMCI_SHARED",
                "compiler:HOSTVMACCESS",
            ],
            "moduleInfo" : {
                "name" : "org.graalvm.nativeimage.builder",
                "exports" : [
                    "com.oracle.svm.hosted                        to java.base",
                    """* to org.graalvm.nativeimage.base,
                            jdk.graal.compiler,
                            org.graalvm.nativeimage.driver,
                            org.graalvm.nativeimage.libjvm,
                            org.graalvm.nativeimage.librarysupport,
                            org.graalvm.nativeimage.junitsupport,
                            org.graalvm.nativeimage.llvm,
                            org.graalvm.nativeimage.bitcode,
                            org.graalvm.nativeimage.agent.jvmtibase,
                            org.graalvm.nativeimage.agent.tracing,
                            org.graalvm.nativeimage.agent.diagnostics,
                            org.graalvm.nativeimage.enterprise.builder.test,
                            org.graalvm.nativeimage.enterprise.testrunner,
                            com.oracle.svm.svm_enterprise,
                            com.oracle.svm.svm_enterprise.llvm,
                            com.oracle.svm_enterprise.ml_dataset,
                            org.graalvm.extraimage.builder,
                            org.graalvm.extraimage.librarysupport,
                            com.oracle.svm.extraimage_enterprise,
                            org.graalvm.nativeimage.foreign,
                            com.oracle.svm.jdwp.server,
                            org.graalvm.truffle.runtime.svm,
                            com.oracle.truffle.enterprise.svm""",
                    "com.oracle.svm.hosted.c.libc to com.oracle.graal.sandbox",
                    "com.oracle.svm.jdwp.bridge                        to com.oracle.svm.jdwp.server",
                    "com.oracle.svm.jdwp.bridge.nativebridge           to com.oracle.svm.jdwp.server",
                    "com.oracle.svm.jdwp.bridge.jniutils               to com.oracle.svm.jdwp.server",
                    "com.oracle.svm.interpreter.metadata               to com.oracle.svm.jdwp.server",
                    "com.oracle.svm.interpreter.metadata.serialization to com.oracle.svm.jdwp.server",
                ],
                "opens" : [
                    "com.oracle.svm.core                          to jdk.graal.compiler",
                    "com.oracle.svm.core.nodes                    to jdk.graal.compiler",
                    "com.oracle.svm.core.graal.amd64              to jdk.graal.compiler",
                    "com.oracle.svm.core.graal.nodes              to jdk.graal.compiler",
                    "com.oracle.svm.core.graal.snippets           to jdk.graal.compiler",
                    "com.oracle.svm.hosted.fieldfolding           to jdk.graal.compiler",
                    "com.oracle.svm.hosted.phases                 to jdk.graal.compiler",
                    "com.oracle.svm.hosted.reflect                to jdk.graal.compiler",
                ],
                "requires": [
                    "java.management",
                    "jdk.management",
                    "transitive org.graalvm.nativeimage",
                    "transitive org.graalvm.nativeimage.base",
                    "transitive org.graalvm.nativeimage.objectfile",
                    "transitive org.graalvm.nativeimage.pointsto",
                    "transitive org.graalvm.nativeimage.guest.staging",
                    "transitive org.graalvm.nativeimage.shared",
                    "transitive org.graalvm.nativeimage.jvmci.shared",
                    "org.graalvm.nativeimage.jvmci.guest.staging",
                    "org.graalvm.collections",
                    "org.graalvm.truffle.compiler",
                    "org.graalvm.nativeimage.configure",
                    "org.graalvm.nativeimage.libgraal",
                    "org.graalvm.espresso.shared.svm",
                    "jdk.graal.compiler.vmaccess",
                ],
                "uses" : [
                    "org.graalvm.nativeimage.Platform",
                    "jdk.graal.compiler.options.OptionDescriptors",
                    "com.oracle.svm.hosted.NativeImageClassLoaderPostProcessing",
                    "com.oracle.svm.hosted.NativeImageGeneratorRunnerProvider",
                    "java.util.spi.ResourceBundleControlProvider",
                    "com.oracle.svm.core.feature.AutomaticallyRegisteredFeatureServiceRegistration",
                    "com.oracle.svm.core.singleton.AutomaticallyRegisteredImageSingletonServiceRegistration",
                ],
                "requiresConcealed": {
                    "jdk.internal.vm.ci": [
                        "jdk.vm.ci.common",
                        "jdk.vm.ci.meta",
                        "jdk.vm.ci.meta.annotation",
                        "jdk.vm.ci.code",
                        "jdk.vm.ci.services",
                        "jdk.vm.ci.runtime",
                        "jdk.vm.ci.amd64",
                        "jdk.vm.ci.aarch64",
                        "jdk.vm.ci.hotspot",
                    ],
                    "java.base": [
                        "sun.reflect.annotation",
                        "sun.reflect.generics.reflectiveObjects",
                        "sun.reflect.generics.repository",
                        "sun.reflect.generics.tree",
                        "sun.reflect.generics.scope",
                        "sun.util.calendar",
                        "sun.util.locale",
                        "sun.security.jca",
                        "sun.security.util",
                        "sun.security.provider",
                        "sun.security.ssl",
                        "com.sun.crypto.provider",
                        "sun.reflect.generics.repository",
                        "sun.util.locale.provider",
                        "sun.util.cldr",
                        "sun.util.resources",
                        "sun.invoke.util",
                        "sun.net",
                    ],
                    "java.management": [
                        "sun.management",
                    ],
                },
            },
            "noMavenJavadoc": True,
            "maven": False,
        },

        "SVM_GRAALOS_SUPPORT": {
            "subDir": "src",
            "dependencies": [
                "com.oracle.svm.graalos",
            ],
            "distDependencies": [
                "SVM_SHARED",
            ],
            "maven": False,
        },

        "SVM_SHARED": {
            "subDir": "src",
            "description" : "Module for sharing code that is used in both, the builder and the guest context",
            "dependencies": [
                "com.oracle.svm.shared",
            ],
            "distDependencies": [
                "sdk:NATIVEIMAGE",
                "sdk:COLLECTIONS",
                "compiler:GRAAL_OPTIONS",
                "espresso-shared:ESPRESSO_SVM",
            ],
            "moduleInfo" : {
                "name" : "org.graalvm.nativeimage.shared",
                "exports" : [
                    "com.oracle.svm.shared.util to svm.graalos.support",
                    """* to
                            com.oracle.svm.extraimage_enterprise,
                            com.oracle.svm.jdwp.server,
                            com.oracle.svm.svm_enterprise,
                            com.oracle.svm.svm_enterprise.llvm,
                            com.oracle.svm_enterprise.ml_dataset,
                            com.oracle.truffle.enterprise.svm,
                            org.graalvm.extraimage.builder,
                            org.graalvm.extraimage.librarysupport,
                            org.graalvm.nativeimage.agent.diagnostics,
                            org.graalvm.nativeimage.agent.jvmtibase,
                            org.graalvm.nativeimage.agent.tracing,
                            org.graalvm.nativeimage.base,
                            org.graalvm.nativeimage.builder,
                            org.graalvm.nativeimage.configure,
                            org.graalvm.nativeimage.driver,
                            org.graalvm.nativeimage.enterprise.builder.test,
                            org.graalvm.nativeimage.enterprise.testrunner,
                            org.graalvm.nativeimage.foreign,
                            org.graalvm.nativeimage.guest,
                            org.graalvm.nativeimage.guest.staging,
                            org.graalvm.nativeimage.jvmci.shared,
                            org.graalvm.nativeimage.junitsupport,
                            org.graalvm.nativeimage.llvm,
                            org.graalvm.nativeimage.bitcode,
                            org.graalvm.nativeimage.pointsto,
                            org.graalvm.truffle.runtime.svm""",
                ],
                "opens" : [],
                "requires": [
                    "transitive org.graalvm.nativeimage",
                    "transitive org.graalvm.espresso.shared.svm",
                ],
                "uses" : [
                    "org.graalvm.nativeimage.Platform",
                ],
            },
            "noMavenJavadoc": True,
            "maven": False,
        },

        "SVM_JVMCI_SHARED": {
            "subDir": "src",
            "description" : "Module for sharing JVMCI contracts between the builder and guest overlays",
            "dependencies": [
                "com.oracle.svm.jvmci.shared",
            ],
            "distDependencies": [
                "sdk:NATIVEIMAGE",
                "SVM_SHARED",
            ],
            "moduleInfo" : {
                "name" : "org.graalvm.nativeimage.jvmci.shared",
                "exports" : [
                    """com.oracle.svm.jvmci.shared.code to
                            jdk.graal.compiler,
                            com.oracle.svm.svm_enterprise,
                            com.oracle.truffle.enterprise.svm,
                            org.graalvm.truffle.runtime.svm,
                            org.graalvm.extraimage.builder,
                            org.graalvm.nativeimage.builder,
                            org.graalvm.nativeimage.foreign,
                            org.graalvm.nativeimage.jvmci.guest,
                            org.graalvm.nativeimage.jvmci.guest.staging,
                            org.graalvm.nativeimage.llvm,
                            org.graalvm.nativeimage.bitcode""",
                    """com.oracle.svm.jvmci.shared.meta to
                            com.oracle.svm.svm_enterprise,
                            com.oracle.truffle.enterprise.svm,
                            org.graalvm.truffle.runtime.svm,
                            org.graalvm.extraimage.builder,
                            org.graalvm.nativeimage.builder,
                            org.graalvm.nativeimage.jvmci.guest,
                            org.graalvm.nativeimage.jvmci.guest.staging,
                            org.graalvm.nativeimage.llvm,
                            org.graalvm.nativeimage.bitcode""",
                ],
                "opens" : [],
                "requires": [
                    "transitive org.graalvm.nativeimage",
                    "transitive org.graalvm.nativeimage.shared",
                    "transitive jdk.internal.vm.ci",
                ],
                "requiresConcealed": {
                    "jdk.internal.vm.ci": [
                        "jdk.vm.ci.code",
                        "jdk.vm.ci.meta",
                    ],
                },
            },
            "noMavenJavadoc": True,
            "maven": False,
        },

        "SVM_JVMCI_GUEST_STAGING": {
            "subDir": "src",
            "description" : "Transitional JVMCI guest staging module",
            "dependencies": [
                "com.oracle.svm.jvmci.guest.staging",
            ],
            "distDependencies": [
                "SVM_JVMCI_SHARED",
                "SVM_GUEST_STAGING",
            ],
            "moduleInfo" : {
                "name" : "org.graalvm.nativeimage.jvmci.guest.staging",
                "exports" : [],
                "opens" : [],
                "requires": [
                    "transitive org.graalvm.nativeimage.jvmci.shared",
                    "transitive org.graalvm.nativeimage.guest.staging",
                ],
            },
            "noMavenJavadoc": True,
            "maven": False,
        },

        "SVM_GUEST_STAGING": {
            "subDir": "src",
            "description" : "Transitional module that is loaded in the builder and the guest context",
            "dependencies": [
                "com.oracle.svm.guest.staging",
                "com.oracle.svm.guest.staging.core.posix",
                "com.oracle.svm.guest.staging.core.windows",
                "com.oracle.svm.core.jni.headers",
            ],
            "distDependencies": [
                "sdk:NATIVEIMAGE",
                "SVM_SHARED",
            ],
            "moduleInfo" : {
                "name" : "org.graalvm.nativeimage.guest.staging",
                "exports" : [
                    """* to org.graalvm.nativeimage.builder,
                            org.graalvm.nativeimage.llvm,
                            org.graalvm.nativeimage.bitcode,
                            org.graalvm.extraimage.builder,
                            org.graalvm.nativeimage.guest,
                            org.graalvm.nativeimage.foreign,
                            org.graalvm.truffle.runtime.svm,
                            org.graalvm.nativeimage.agent.jvmtibase,
                            org.graalvm.nativeimage.enterprise.testrunner,
                            com.oracle.truffle.enterprise.svm,
                            com.oracle.svm.svm_enterprise""",
                    """com.oracle.svm.core.jni.headers to org.graalvm.nativeimage.agent.tracing,
                            org.graalvm.nativeimage.agent.diagnostics""",
                ],
                "opens" : [],
                "requires": [
                    "transitive org.graalvm.nativeimage",
                    "jdk.graal.compiler.options",
                ],
                "uses" : [
                    "org.graalvm.nativeimage.Platform",
                ],
            },
            "noMavenJavadoc": True,
            "maven": False,
        },

        "SVM_GUEST": {
            "subDir": "src",
            "description" : "SubstrateVM image guest context components",
            "dependencies": [
                "com.oracle.svm.guest",
            ],
            "distDependencies": [
                "sdk:NATIVEIMAGE",
                "SVM_GUEST_STAGING",
                "SVM_SHARED",
            ],
            "moduleInfo" : {
                "name" : "org.graalvm.nativeimage.guest",
                "exports" : [],
                "opens" : [],
                "requires": [
                    "transitive org.graalvm.nativeimage",
                    "transitive org.graalvm.nativeimage.guest.staging",
                ],
                "requiresConcealed": {
                    "java.base": [
                        "jdk.internal.misc",
                    ],
                },
                "uses" : [
                    "org.graalvm.nativeimage.Platform",
                ],
            },
            "noMavenJavadoc": True,
            "maven": False,
        },

        "SVM_JVMCI_GUEST": {
            "subDir": "src",
            "description" : "JVMCI guest context components",
            "dependencies": [
                "com.oracle.svm.jvmci.guest",
            ],
            "distDependencies": [
                "SVM_JVMCI_GUEST_STAGING",
                "SVM_GUEST",
            ],
            "moduleInfo" : {
                "name" : "org.graalvm.nativeimage.jvmci.guest",
                "exports" : [],
                "opens" : [],
                "requires": [
                    "transitive org.graalvm.nativeimage.jvmci.guest.staging",
                    "transitive org.graalvm.nativeimage.guest",
                ],
            },
            "noMavenJavadoc": True,
            "maven": False,
        },

        "SVM_CAPNPROTO_RUNTIME" : {
            "subDir" : "src",
            "description" : "Capn Proto Runtime shaded module.",
            "sourceDirs" : ["src"],
            "javaCompliance" : "17+",
            "dependencies" : [
                "com.oracle.svm.shaded.org.capnproto",
            ],
             "moduleInfo" : {
                "name" : "org.graalvm.nativeimage.shaded.capnproto",
                 "exports" : [
                    "com.oracle.svm.shaded.org.capnproto",
                 ]
            },
            "allowsJavadocWarnings" : True,
            "noMavenJavadoc": True,
            "maven": False,
        },

        "JVMTI_AGENT_BASE": {
            "subDir": "src",
            "description": "Base framework for creating a JVMTI agent.",
            "dependencies": [
                "com.oracle.svm.jvmtiagentbase",
            ],
            "distDependencies": [
                "SVM",
                "SVM_DRIVER",
            ],
            "moduleInfo" : {
                "name" : "org.graalvm.nativeimage.agent.jvmtibase",
                "exports" : [
                    "com.oracle.svm.jvmtiagentbase",
                    "com.oracle.svm.jvmtiagentbase.jvmti",
                ],
                "requires": [
                  "org.graalvm.nativeimage.builder",
                ],
            },
            "maven": False,
        },

        "LIBRARY_SUPPORT": {
            "subDir": "src",
            "description" : "Native Image feature-based support for important non-JDK languages (e.g. Groovy)",
            "dependencies": [
                "com.oracle.svm.polyglot",
            ],
            "distDependencies": [
                "sdk:NATIVEIMAGE",
            ],
            "moduleInfo" : {
                "name" : "org.graalvm.nativeimage.librarysupport",
                "exports" : [
                    "* to org.graalvm.nativeimage.builder",
                ],
                "requires": [
                  "jdk.graal.compiler",
                ],
            },
            "noMavenJavadoc": True,
            "maven": False,
        },

        "JUNIT_SUPPORT": {
            "subDir": "src",
            "description" : "SubstrateVM support for building JUnit test into image",
            "dependencies": [
                "com.oracle.svm.junit",
            ],
            # The JUnit feature runs in the application VM. It only needs the shared APIs.
            "distDependencies": [
                "sdk:NATIVEIMAGE",
                "SVM_SHARED",
                "compiler:GRAAL_OPTIONS",
                "mx:JUNIT_TOOL",
            ],
            "moduleInfo" : {
                "name" : "org.graalvm.nativeimage.junitsupport",
                "exports" : [
                    "* to org.graalvm.nativeimage.builder,org.graalvm.nativeimage.base,org.graalvm.nativeimage.pointsto"
                ],
                "requires" : [
                    "static com.oracle.mxtool.junit",
                    "static junit",
                    "static hamcrest",
                    "org.graalvm.collections",
                ]
            },
            "noMavenJavadoc": True,
            "maven": False,
        },

        "OBJECTFILE": {
            "subDir": "src",
            "description" : "SubstrateVM object file writing library",
            "dependencies": [
                "com.oracle.objectfile"
            ],
            "distDependencies": [
                "sdk:NATIVEIMAGE",
                "compiler:GRAAL",
            ],
            "moduleInfo" : {
              "name" : "org.graalvm.nativeimage.objectfile",
              "exports" : [
                "com.oracle.objectfile",
                "com.oracle.objectfile.io",
                "com.oracle.objectfile.debuginfo",
                "com.oracle.objectfile.debugentry",
                "com.oracle.objectfile.debugentry.range",
                "com.oracle.objectfile.macho",
                "com.oracle.objectfile.elf",
              ],

              "requiresConcealed" : {
                "java.base" : [
                  "sun.nio.ch",
                  "jdk.internal.ref",
                ],
              },
              "requires": [
                "org.graalvm.collections",
              ],
            },
            "noMavenJavadoc": True,
            "maven": False,
        },

        "TRUFFLE_RUNTIME_SVM_VERSION": {
            "type": "dir",
            "platformDependent": False,
            "layout": {
                "META-INF/graalvm/org.graalvm.truffle.runtime.svm/version": "dependency:sdk:VERSION/version",
            },
            "description": "SVM Runtime for Truffle version.",
            "maven": False,
        },

        "SVM_TRUFFLE_CHECKPOINT": {
            "subDir": "src",
            "description": "Cooperative guest checkpoints for Native Image development sessions.",
            "dependencies": ["com.oracle.svm.truffle.checkpoint"],
            "distDependencies": ["SVM", "sdk:POLYGLOT", "truffle:TRUFFLE_REPLAY"],
            "optionalDependencies": ["SVM"],
            "maven": {
                "artifactId": "truffle-checkpoint",
                "tag": ["default", "public"],
            },
        },

        "TRUFFLE_RUNTIME_SVM": {
            "subDir": "src",
            "description" : "SVM Runtime for Truffle languages.",
            "dependencies": [
                "com.oracle.svm.truffle",
                "com.oracle.svm.truffle.nfi",
                "com.oracle.svm.truffle.nfi.posix",
                "com.oracle.svm.truffle.nfi.windows",
                "TRUFFLE_RUNTIME_SVM_VERSION",
            ],
            "distDependencies": [
                "SVM",
                "OBJECTFILE",
                "POINTSTO",
                "truffle:TRUFFLE_RUNTIME",
                "truffle:TRUFFLE_ISOLATE",
            ],
            "optionalDependencies": [
                "truffle:TRUFFLE_ISOLATE",
            ],
            "moduleInfo" : {
                "name" : "org.graalvm.truffle.runtime.svm",
                "exports" : [
                    "com.oracle.svm.truffle.api to org.graalvm.truffle",
                    "* to org.graalvm.truffle.runtime.svm,com.oracle.truffle.enterprise.svm",
                ],
                "opens" : [
                    "com.oracle.svm.truffle to org.graalvm.nativeimage.builder,jdk.graal.compiler",
                    "com.oracle.svm.truffle.nfi to org.graalvm.nativeimage.builder,jdk.graal.compiler",
                    "com.oracle.svm.truffle.nfi.windows to org.graalvm.nativeimage.builder,jdk.graal.compiler",
                    "com.oracle.svm.truffle.nfi.posix to org.graalvm.nativeimage.builder,jdk.graal.compiler",
                    "com.oracle.svm.truffle.api to org.graalvm.nativeimage.builder,jdk.graal.compiler",
                    "com.oracle.svm.truffle.buildtime to org.graalvm.nativeimage.builder,jdk.graal.compiler",
                    "com.oracle.svm.truffle.isolated to org.graalvm.nativeimage.builder,jdk.graal.compiler",
                ],
                "requires": [
                    "java.management",
                    "jdk.management",
                    # the runtime might not be available at runtime
                    # the module can still be used with the TruffleBaseFeature
                    "static org.graalvm.truffle.runtime",
                    "static org.graalvm.truffle.isolate",
                    "static org.graalvm.jniutils",
                    "static org.graalvm.nativebridge",
                    "jdk.graal.compiler",
                    "org.graalvm.collections",
                    "org.graalvm.polyglot",
                    "org.graalvm.truffle.compiler",
                ],
                "requiresConcealed": {
                    "jdk.internal.vm.ci": [
                        "jdk.vm.ci.common",
                        "jdk.vm.ci.meta",
                        "jdk.vm.ci.meta.annotation",
                        "jdk.vm.ci.code",
                        "jdk.vm.ci.services",
                        "jdk.vm.ci.runtime",
                        "jdk.vm.ci.amd64",
                        "jdk.vm.ci.aarch64",
                        "jdk.vm.ci.hotspot",
                    ],
                    "java.management": [
                        "sun.management",
                    ],
                },
            },
            "noMavenJavadoc": True,
            "maven": False,
        },

        "TRUFFLE_GRAALVM_SUPPORT" : {
          "native" : True,
          "description" : "Truffle support distribution for SVM",
          "layout" : {
            "native-image.properties" : "file:mx.substratevm/macro-truffle.properties",
          },
          "maven" : False,
        },

        "TRUFFLE_SVM_GRAALVM_SUPPORT" : {
          "native" : True,
          "description" : "Truffle support distribution for SVM",
          "layout" : {
            "native-image.properties" : "file:mx.substratevm/macro-truffle-svm.properties",
          },
          "maven" : False,
        },

        #
        # Native Projects
        #
        "SVM_HOSTED_NATIVE": {
            "native": True,
            "platformDependent" : True,
            "platforms" : [
                "linux-amd64",
                "darwin-amd64",
                "windows-amd64",
            ],
            "os": {
                "linux": {
                    "layout": {
                        # on linux we want os-arch/libc directory structure
                        "./": [
                            "dependency:com.oracle.svm.native.libchelper/*",
                            "dependency:com.oracle.svm.native.libzstd/*",
                            "dependency:com.oracle.svm.native.jvm.posix/*",
                            "dependency:svm-static-library-symbols/*",
                            "dependency:com.oracle.svm.native.libcontainer/*",
                            "file:debug/include",
                            "file:src/com.oracle.svm.core/src/com/oracle/svm/core/gc/shared/include",
                            "file:src/com.oracle.svm.core/src/com/oracle/svm/core/gc/shenandoah/include",
                        ],
                    },
                },
                "<others>": {
                    "layout": {
                        "./": [
                            "file:src/com.oracle.svm.core/src/com/oracle/svm/core/gc/shared/include",
                        ],
                        # on all other os's we don't want libc specific subdirectories
                        "include/": [
                            "dependency:com.oracle.svm.native.libchelper/include/*",
                            "file:debug/include/*",
                        ],
                        "<os>-<arch>/": [
                            "dependency:com.oracle.svm.native.libchelper/<os>-<arch>/default/*",
                            "dependency:com.oracle.svm.native.libzstd/<os>-<arch>/default/*",
                            "dependency:com.oracle.svm.native.jvm.posix/<os>-<arch>/default/*",
                            "dependency:svm-static-library-symbols/<os>-<arch>/default/*",
                            "dependency:com.oracle.svm.native.darwin/*",
                            "dependency:com.oracle.svm.native.jvm.windows/*",
                        ],
                    },
                },
            },
            "description" : "SubstrateVM image builder native components",
            "noMavenJavadoc": True,
            "maven": False,
        },

        #
        # Internal Distributions
        #
        "SVM_DRIVER": {
            "subDir": "src",
            "description" : "SubstrateVM native-image building tool",
            "mainClass": "com.oracle.svm.driver.NativeImage",
            "dependencies": [
                "com.oracle.svm.driver",
                "com.oracle.svm.driver.launcher",
                "svm-compiler-flags-builder",
            ],
            "distDependencies": [
                "SVM",
            ],
            "moduleInfo" : {
              "name" : "org.graalvm.nativeimage.driver",
              "exports" : [
                "com.oracle.svm.driver",
                "com.oracle.svm.driver.metainf",
              ],
              "uses" : [
                "jdk.graal.compiler.options.OptionDescriptors",
              ],
              "requires" : [
                "org.graalvm.nativeimage.configure",
                "org.graalvm.nativeimage.builder",
                "java.management",
                "jdk.management",
                "jdk.graal.compiler",
                "org.graalvm.collections",
              ],
            },
            "maven": False,
        },

        "SVM_AGENT": {
            "subDir": "src",
            "description" : "SubstrateVM native-image-agent library",
            "dependencies": [
                "com.oracle.svm.agent",
            ],
            "distDependencies": [
                "JVMTI_AGENT_BASE",
                "SVM",
                "SVM_DRIVER",
                "SVM_CONFIGURE",
                "NATIVE_IMAGE_BASE",
                "compiler:GRAAL",
                "sdk:NATIVEIMAGE",
                "sdk:COLLECTIONS",
            ],
            "moduleInfo" : {
                "name" : "org.graalvm.nativeimage.agent.tracing",
                "exports" : [
                    "com.oracle.svm.agent",
                ],
                "requiresConcealed" : {
                    "jdk.internal.vm.ci" : [
                        "jdk.vm.ci.meta",
                        "jdk.vm.ci.meta.annotation",
                    ],
                },
                "requires": [
                  "jdk.graal.compiler",
                  "org.graalvm.collections",
                  "org.graalvm.nativeimage.builder",
                  "org.graalvm.nativeimage.configure",
                ],
            },
            # vm: included as binary, tool descriptor intentionally not copied
            "maven": False,
        },

        "SVM_DIAGNOSTICS_AGENT": {
            "subDir": "src",
            "description" : "Native-image diagnostics agent",
            "dependencies": [
                "com.oracle.svm.diagnosticsagent",
            ],
            "distDependencies": [
                "JVMTI_AGENT_BASE",
                "SVM",
            ],
            "moduleInfo" : {
                "name" : "org.graalvm.nativeimage.agent.diagnostics",
                "exports" : [
                    "com.oracle.svm.diagnosticsagent",
                ],
                "requires": [
                  "org.graalvm.collections",
                  "org.graalvm.nativeimage.builder",
                ],
            },
            "maven": False,
        },

        "SVM_CONFIGURE": {
            "subDir": "src",
            "description" : "SubstrateVM native-image configuration tool",
            "mainClass": "com.oracle.svm.configure.ConfigurationTool",
            "dependencies": [
                "com.oracle.svm.configure",
            ],
            "distDependencies": [
                "NATIVE_IMAGE_BASE",
                "SVM_SHARED",
            ],
            "moduleInfo" : {
                "name" : "org.graalvm.nativeimage.configure",
                "exports" : [
                    "* to org.graalvm.nativeimage.agent.tracing",
                    "com.oracle.svm.configure",
                    "com.oracle.svm.configure.config",
                    "com.oracle.svm.configure.config.conditional",
                    "com.oracle.svm.configure.command",
                ],
                "requires": [
                  "jdk.graal.compiler",
                  "org.graalvm.collections",
                ],
            },
            "maven": False,
        },

        "SVM_LIBJVM" : {
            "subDir": "src",
            "description" : "SubstrateVM based libjvm",
            "dependencies": [
                "com.oracle.svm.libjvm",
            ],
            "distDependencies": [
                "SVM",
            ],
            "moduleInfo" : {
                "name" : "org.graalvm.nativeimage.libjvm",
                "exports" : [
                    "com.oracle.svm.libjvm.buildtime",
                ],
                "requires" : [
                    "org.graalvm.nativeimage.builder",
                ],
            },
            "maven": False,
        },

        "NATIVE_IMAGE_BASE": {
            "subDir": "src",
            "description" : "Native Image base that can be shared by native image building and pointsto.",
            "dependencies": [
                "com.oracle.svm.common",
                "com.oracle.svm.util",
                "com.oracle.svm.sdk",
            ],
            "distDependencies": [
                "compiler:GRAAL",
                "compiler:VMACCESS",
                "compiler:HOSTVMACCESS",
                "sdk:NATIVEIMAGE",
                "sdk:NATIVEIMAGE_LIBGRAAL",
                "SVM_SHARED",
            ],
            "exclude": [
            ],
            "moduleInfo" : {
                "name" : "org.graalvm.nativeimage.base",
                "requires" : [
                    # workaround for GR-47773 on the module-path which requires java.sql (like truffle) or java.xml.
                    # They are only needed if something else needs them: a small JDK without them must be able to
                    # run the image builder (see `mx smalljdktest`).
                    "static java.sql",
                    "static java.xml",
                    "org.graalvm.collections",
                ],
                "exports" : [
                    """com.oracle.svm.util* to org.graalvm.nativeimage.pointsto,
                           org.graalvm.nativeimage.builder,
                           org.graalvm.nativeimage.configure,
                           org.graalvm.nativeimage.librarysupport,
                           org.graalvm.nativeimage.driver,
                           org.graalvm.nativeimage.libjvm,
                           org.graalvm.nativeimage.llvm,
                           org.graalvm.nativeimage.bitcode,
                           org.graalvm.nativeimage.agent.jvmtibase,
                           org.graalvm.nativeimage.agent.tracing,
                           org.graalvm.nativeimage.agent.diagnostics,
                           org.graalvm.nativeimage.junitsupport,
                           com.oracle.svm.svm_enterprise,
                           com.oracle.svm_enterprise.ml_dataset,
                           org.graalvm.extraimage.builder,
                           com.oracle.svm.extraimage_enterprise,
                           org.graalvm.extraimage.librarysupport,
                           org.graalvm.nativeimage.foreign,
                           org.graalvm.truffle.runtime.svm,
                           com.oracle.truffle.enterprise.svm,
                           org.graalvm.nativeimage.enterprise.testrunner""",
                    """com.oracle.svm.common.meta to org.graalvm.nativeimage.pointsto,
                           org.graalvm.nativeimage.builder,
                           org.graalvm.nativeimage.llvm,
                           org.graalvm.nativeimage.bitcode,
                           org.graalvm.extraimage.builder,
                           org.graalvm.nativeimage.foreign,
                           org.graalvm.truffle.runtime.svm,
                           com.oracle.truffle.enterprise.svm""",
                    """com.oracle.svm.sdk.staging.hosted.layeredimage to org.graalvm.nativeimage.pointsto,
                           org.graalvm.nativeimage.builder""",
                    """com.oracle.svm.sdk.staging.layeredimage to org.graalvm.nativeimage.pointsto,
                           org.graalvm.nativeimage.builder""",
                ],
                "uses" : [
                    "jdk.graal.compiler.vmaccess.VMAccess.Builder"
                ]
            },
            "noMavenJavadoc": True,
            "maven": False,
        },

        "POINTSTO": {
            "subDir": "src",
            "description" : "SubstrateVM static analysis to find reachable code for ahead-of-time compilation",
            "dependencies": [
                "com.oracle.svm.util",
                "com.oracle.graal.pointsto",
            ],
            "distDependencies": [
                "compiler:GRAAL",
                "NATIVE_IMAGE_BASE",
                "SVM_SHARED",
            ],
            "exclude": [
            ],
            "moduleInfo" : {
              "name" : "org.graalvm.nativeimage.pointsto",
              "exports" : [
                "com.oracle.graal.pointsto",
                "com.oracle.graal.pointsto.api",
                "com.oracle.graal.pointsto.heap",
                "com.oracle.graal.pointsto.heap.value",
                "com.oracle.graal.pointsto.reports",
                "com.oracle.graal.pointsto.constraints",
                "com.oracle.graal.pointsto.util",
                "com.oracle.graal.pointsto.meta",
                "com.oracle.graal.pointsto.flow",
                "com.oracle.graal.pointsto.flow.builder",
                "com.oracle.graal.pointsto.nodes",
                "com.oracle.graal.pointsto.phases",
                "com.oracle.graal.pointsto.results",
                "com.oracle.graal.pointsto.typestate",
                "com.oracle.graal.pointsto.infrastructure",
                "com.oracle.graal.pointsto.flow.context.object",
                "com.oracle.graal.pointsto.flow.context.bytecode",
              ],
              "requires": [
                "java.management",
                "jdk.management",
                "org.graalvm.collections",
                "org.graalvm.nativeimage",
                "jdk.graal.compiler.vmaccess",
              ],
              "requiresConcealed" : {
                "java.management": [
                  "sun.management",
                ],
                "jdk.internal.vm.ci" : [
                  "jdk.vm.ci.meta",
                  "jdk.vm.ci.meta.annotation",
                  "jdk.vm.ci.common",
                  "jdk.vm.ci.code",
                  "jdk.vm.ci.runtime",
                ],
              }
            },
            "noMavenJavadoc": True,
            "maven": False,
        },

        "STANDALONE_POINTSTO": {
            "subDir": "src",
            "description" : "A standalone version of SubstrateVM static analysis to use for general pointsto analysis",
            "dependencies": [
                "com.oracle.graal.pointsto.standalone",
            ],
            "distDependencies": [
                "compiler:GRAAL",
                "NATIVE_IMAGE_BASE",
                "SVM_SHARED",
                "POINTSTO",
                "compiler:HOSTVMACCESS"
            ],
            "exclude": [
            ],
            "moduleInfo" : {
                "name" : "org.graalvm.nativeimage.pointsto.standalone",
                "exports" : [
                    "com.oracle.graal.pointsto.standalone",
                    "com.oracle.graal.pointsto.standalone.plugins",
                ],
                "requires": [
                    "java.management",
                    "jdk.management",
                    "org.graalvm.collections",
                    "jdk.graal.compiler.vmaccess",
                    "org.graalvm.nativeimage",
                ],
                "requiresConcealed" : {
                    "java.management": [
                        "sun.management",
                    ],
                    "jdk.internal.vm.ci" : [
                        "jdk.vm.ci.meta",
                        "jdk.vm.ci.meta.annotation",
                        "jdk.vm.ci.common",
                        "jdk.vm.ci.code",
                        "jdk.vm.ci.runtime",
                    ]
                }
            },
            "noMavenJavadoc": True,
            "maven": False,
        },

        "STANDALONE_POINTSTO_TESTS" : {
            "subDir": "src",
            "relpath" : True,
            "dependencies" : [
                "com.oracle.graal.pointsto.standalone.test",
            ],
            "unittestConfig" : "standalone-pointsto-unittest",
            "distDependencies": [
                "mx:JUNIT_TOOL",
                "sdk:NATIVEIMAGE",
                "STANDALONE_POINTSTO",
                "SVM_GUEST_STAGING",
            ],
            "testDistribution" : True,
        },

        "SVM_HOSTED_TESTS" : {
          "subDir": "src",
          "relpath" : True,
          "dependencies" : [
            "com.oracle.svm.test.junit.hosted",
            "com.oracle.svm.configure.test",
          ],
          "unittestConfig" : "svm-hosted-tests",
          "distDependencies": [
            "mx:JUNIT_TOOL",
            "SVM",
            "SVM_DRIVER",
            "SVM_CONFIGURE",
            "SVM_GUEST",
            "SVM_FOREIGN",
            "SVM_TEST_API",
            "compiler:GRAAL_TEST",
          ],
          "testDistribution" : True,
        },

        "SVM_TEST_API": {
            "subDir": "src",
            "description": "Shared declarations for Native Image tests",
            "dependencies": [
                "com.oracle.svm.test.api",
            ],
            "moduleInfo": {
                "name": "org.graalvm.nativeimage.test.api",
                "exports": [
                    "com.oracle.svm.test.api",
                ],
            },
            "maven": False,
            "testDistribution": True,
        },

        "SVM_NATIVE_UNITTESTS" : {
          "subDir": "src",
          "relpath" : True,
          "dependencies" : [
            "com.oracle.svm.test.junit.desktop",
            "com.oracle.svm.test.junit.nativeimage",
            "com.oracle.svm.test.junit.shared",
            "SVM_TEST_RESOURCE_WITH_SPACE",
          ],
          "distDependencies": [
            "mx:JUNIT_TOOL",
            "sdk:NATIVEIMAGE",
            "SVM",
            "SVM_CONFIGURE",
            "SVM_TEST_API",
          ],
          "testDistribution" : True,
        },

        # Tests that need the Truffle API (built with --macro:truffle); kept out of SVM_NATIVE_UNITTESTS so the
        # default svmjunit image does not include Truffle.
        "SVM_TRUFFLE_TESTS" : {
          "subDir": "src",
          "relpath" : True,
          "dependencies" : [
            "com.oracle.svm.truffle.test",
          ],
          "distDependencies": [
            "mx:JUNIT_TOOL",
            "sdk:NATIVEIMAGE",
            "SVM",
            "SVM_TEST_API",
            "truffle:TRUFFLE_API",
          ],
          "testDistribution" : True,
        },

        # Special test distribution used for testing inclusion of resources from jar files with a space in their name.
        # The space in the distribution name is intentional.
        "SVM_TESTS WITH SPACE" : {
            "subDir": "src",
            "relpath" : True,
            "dependencies" : [
                "com.oracle.svm.with.space.test",
            ],
            "distDependencies": [
                "sdk:NATIVEIMAGE",
                "mx:JUNIT_TOOL",
            ],
            "testDistribution" : True,
        },

        # Only runtime bytecodes needed by snippets, generated stubs and VM entry points in the
        # isolated guest. Do not expose the builder, its features or its service providers.
        # Preserve the qualified exports to the builder module in the separate guest module layer.
        # Remove entries as the respective method bodies move to guest staging.
        "SVM_GUEST_SNIPPETS" : {
            "class" : "GuestRuntimeBytecodes",
            "description" : "Native Image runtime bytecodes for the isolated VMAccess",
            "layout" : {
                # TruffleAPIFeature checks the builder version in the guest without loading hosted Truffle classes.
                "META-INF/graalvm/org.graalvm.truffle.runtime.svm/version" : "dependency:sdk:VERSION/version",
                # The embedded driver discovers its core API options from the guest module.
                "META-INF/services/jdk.graal.compiler.options.OptionDescriptors" : "string:com.oracle.svm.core.NativeImageClassLoaderOptions_OptionDescriptors\ncom.oracle.svm.core.SubstrateOptions_OptionDescriptors\ncom.oracle.svm.core.SubstrateOptions_ConcealedOptions_OptionDescriptors\ncom.oracle.svm.core.option.CommonOptions_OptionDescriptors\n",
                # The guest runs C header callbacks, including the built-in isolate header.
                "graal_isolate.preamble" : "extracted-dependency:SVM/graal_isolate.preamble",
                "META-INF/MANIFEST.MF" : "string:Manifest-Version: 1.0\nAutomatic-Module-Name: org.graalvm.nativeimage.builder\n\n",
            },
            # Packages relative to com.oracle.svm. Nested classes are listed explicitly.
            "guestClasses" : {
                # Guest language configuration, optimized call targets and compiler metadata.
                "TRUFFLE_RUNTIME_SVM" : {
                    "truffle" : [
                        "HasStackSpaceCheck", "NeedsAllEncodings", "SubstrateTruffleCompilationIdentifier", "SubstrateTruffleCompilationIdentifier.1",
                        "Target_com_oracle_truffle_api_staticobject_StaticShape_Builder", "Target_com_oracle_truffle_api_staticobject_StaticShape_Builder.ExceptionCache",
                        "Target_com_oracle_truffle_runtime_OptimizedCallTarget",
                        "Target_com_oracle_truffle_runtime_OptimizedCallTarget.TransformToTrue", "TruffleJitEnabled", "TruffleStaticObjectsEnabled", "TruffleSupport",
                    ],
                    "truffle.api" : [
                        "DeoptAnchorNode", "DeoptimizedResultException", "SubstrateCompilableTruffleAST", "SubstrateFastThreadLocal",
                        "SubstrateKnownTruffleTypes", "SubstrateKnownTruffleTypes.Prebound",
                        "SubstrateOptimizedCallTarget", "SubstrateOptimizedCallTarget.I2CAdapterFunctionPointer", "SubstrateOptimizedCallTarget.StandardEntryFunctionPointer",
                        "SubstrateOptimizedCallTargetInstalledCode", "SubstrateOptimizedCallTargetInstalledCode.WeakCallTargetRef",
                        "SubstratePEGraphDecoder", "SubstratePartialEvaluator", "SubstratePostPartialEvaluationSuite",
                        "SubstrateThreadLocalHandshake", "SubstrateThreadLocalHandshakeSnippets", "SubstrateThreadLocalHandshakeSnippets.SafepointLowering",
                        "SubstrateTruffleCompiler", "SubstrateTruffleCompilerImpl", "SubstrateTruffleCompilerImpl.1",
                        "SubstrateTruffleGraphBuilderPlugins", "SubstrateTruffleGraphBuilderPlugins.1",
                        "SubstrateTruffleField", "SubstrateTruffleMethod", "SubstrateTruffleOptions", "SubstrateTruffleRuntime", "SubstrateTruffleRuntime.1",
                        "SubstrateTruffleRuntime.SingleThreadedCompilationTask", "SubstrateTruffleSupport", "SubstrateTruffleType",
                        "SubstrateTruffleVirtualThreadSupport", "Target_java_lang_VirtualThread_Truffle", "TruffleBoundaryPhase", "TruffleField", "TruffleMethod", "TruffleType",
                    ],
                },
                "NATIVE_IMAGE_BASE" : {
                    "util" : [
                        "GlobUtils", "GlobUtils.GlobToken", "GlobUtils.GlobToken.Kind",
                        "GuestAnnotationAccess", "JVMCIReflectionUtil", "NativeImageResourcePathRepresentation", "RuntimeAnnotated",
                    ],
                },
                "SVM" : {
                    "core" : [
                        "AnalyzeJavaHomeAccessEnabled", "ArenaIntrinsics", "AssertionsSupport",
                        "AssertionsSupport.ClassLoaderAssertionStatusDirectives", "BaseProcessPropertiesSupport",
                        "CGlobalDataPointerSingleton", "CPUFeatureAccess", "CPUFeatureAccessImpl",
                        "CalleeSavedRegisters", "CalleeSavedRegisters.RegisterDump", "ClassLoaderSupport",
                        "ClassLoaderSupport.ConditionWithOrigin", "CodeSynchronizationOperations", "ForeignSupport",
                        "FrameAccess", "FutureDefaultsOptions", "FutureDefaultsOptions.1",
                        "FutureDefaultsOptions_OptionDescriptors", "FutureDefaultsOptions_OptionDescriptors.1",
                        "GCRelatedMXBeans", "IsolateListenerSupport", "IsolateListenerSupport.IsolateListener",
                        "Isolates", "JavaMainWrapper", "JavaMainWrapper.EnterAttachThreadForShutdown",
                        "JavaMainWrapper.EnterCreateIsolateWithCArgumentsPrologue",
                        "JavaMainWrapper__createMainIsolate0__org_graalvm_nativeimage_Isolate__Iorg_graalvm_nativeimage_c_type_CCharPointerPointer",
                        "JavaMainWrapper__detachCurrentThread__V",
                        "JavaMainWrapper__dispatchUncaughtException__I__java_lang_Throwable",
                        "JavaMainWrapper__getJavaStackSize__J", "JavaMainWrapper__initRunCore0__I",
                        "JavaMainWrapper__printVmInfo__V", "JavaMainWrapper__reassignMainThreadObject__V",
                        "JavaMainWrapper__runShutdownOnInitialThread0__V__org_graalvm_nativeimage_Isolate",
                        "JavaMainWrapper__startAndJoinMainRunner0__I__org_graalvm_nativeimage_IsolateJorg_graalvm_nativeimage_c_type_WordPointerorg_graalvm_nativeimage_c_function_CFunctionPointer",
                        "LibCHelper", "MemoryWalker", "MemoryWalker.ImageHeapRegionVisitor",
                        "MemoryWalker.NativeImageHeapRegionAccess", "MissingRegistrationSupport",
                        "NativeImageClassLoaderOptions", "NativeImageClassLoaderOptions_OptionDescriptors", "NativeImageClassLoaderOptions_OptionDescriptors.1",
                        "MissingRegistrationUtils", "MissingRegistrationUtils.1",
                        "MissingRegistrationUtils.ExitException", "MultiLayeredStaticFieldsBase",
                        "NativeSecureRandomFilesCloserTearDownHook", "OS", "PosixSunSecuritySubstitutions",
                        "PreMainSupport", "RegisterDumper", "ReservedRegisters", "RuntimeRandomness",
                        "RuntimeRandomnessSupport", "RuntimeRandomnessSupport.NonBlockingRandom",
                        "SkipEpilogueSafepointCheck", "SkipStackOverflowCheck", "StaticFieldsSupport",
                        "StaticFieldsSupport.StaticFieldBaseProxyNode",
                        "StaticFieldsSupport.StaticFieldResolvedBaseNode", "SubstrateControlFlowIntegrity",
                        "SubstrateDiagnostics", "SubstrateDiagnostics.DiagnosticLevel",
                        "SubstrateDiagnostics.DiagnosticThunk", "SubstrateDiagnostics.DiagnosticThunkRegistry",
                        "SubstrateDiagnostics.DumpBuildTimeInfo", "SubstrateDiagnostics.DumpCodeCacheHistory",
                        "SubstrateDiagnostics.DumpCommandLine", "SubstrateDiagnostics.DumpCounters",
                        "SubstrateDiagnostics.DumpCurrentThreadDecodedStackTrace",
                        "SubstrateDiagnostics.DumpCurrentThreadFrameAnchors",
                        "SubstrateDiagnostics.DumpCurrentThreadLocals",
                        "SubstrateDiagnostics.DumpCurrentVMOperation", "SubstrateDiagnostics.DumpDeoptStubPointer",
                        "SubstrateDiagnostics.DumpInstructions", "SubstrateDiagnostics.DumpOtherStackTraces",
                        "SubstrateDiagnostics.DumpRecentDeoptimizations", "SubstrateDiagnostics.DumpRegisters",
                        "SubstrateDiagnostics.DumpRuntimeCodeInfoMemory", "SubstrateDiagnostics.DumpRuntimeInfo",
                        "SubstrateDiagnostics.DumpThreads", "SubstrateDiagnostics.DumpTopOfCurrentThreadStack",
                        "SubstrateDiagnostics.DumpVMOperationHistory", "SubstrateDiagnostics.FatalErrorState",
                        "SubstrateDiagnostics.ImageCodeLocationInfoPrinter", "SubstrateDiagnostics.Options",
                        "SubstrateDiagnostics_Options_OptionDescriptors", "SubstrateExitHandlerStartupHook",
                        "SharedConstants", "SubstrateMetadata",
                        "SubstrateOptions", "SubstrateOptions.1", "SubstrateOptions.10", "SubstrateOptions.11",
                        "SubstrateOptions.12", "SubstrateOptions.2", "SubstrateOptions.3", "SubstrateOptions.4",
                        "SubstrateOptions.5", "SubstrateOptions.6", "SubstrateOptions.7", "SubstrateOptions.8",
                        "SubstrateOptions.9", "SubstrateOptions.ConcealedOptions",
                        "SubstrateOptions.ConcealedOptions.1", "SubstrateOptions.DeprecatedOptions",
                        "SubstrateOptions.DeprecatedOptions.1", "SubstrateOptions.DeprecatedOptions.2",
                        "SubstrateOptions.DeprecatedOptions.3", "SubstrateOptions.GCGroup", "SubstrateOptions.OptionEnabledHandler",
                        "SubstrateOptions.ReportingMode", "SubstrateOptions.TruffleStableOptions",
                        "SubstrateOptions.ValueUpdateHandler",
                        "SubstrateOptions_ConcealedOptions_OptionDescriptors", "SubstrateOptions_ConcealedOptions_OptionDescriptors.1",
                        "SubstrateOptions_DeprecatedOptions_OptionDescriptors",
                        "SubstrateOptions_OptionDescriptors", "SubstrateOptions_OptionDescriptors.1",
                        "SubstrateOptions_TruffleStableOptions_OptionDescriptors", "SubstrateSegfaultHandler",
                        "SubstrateSegfaultHandler.ConcealedOptions",
                        "SubstrateSegfaultHandler.SingleIsolateSegfaultSetup",
                        "SubstrateSegfaultHandlerStartupHook", "SubstrateTarget",
                        "Target_com_oracle_svm_shared_util_SubstrateUtil", "Target_java_io_FilterInputStream",
                        "Target_java_lang_Terminator", "Target_sun_security_provider_NativePRNG",
                        "Target_sun_security_provider_NativePRNG_RandomIO", "UnsafeMemoryUtil", "VM",
                        "VMInspectionOptions", "VMInspectionOptions.DeprecatedOptions",
                        "VMInspectionOptions.DeprecatedOptions.1", "VMInspectionOptions_OptionDescriptors",
                        "WeakIdentityHashMap", "WeakIdentityHashMap.Entry", "WeakIdentityHashMap.EntryIterator",
                        "WeakIdentityHashMap.EntrySet", "WeakIdentityHashMap.EntrySpliterator",
                        "WeakIdentityHashMap.HashIterator", "WeakIdentityHashMap.KeyIterator",
                        "WeakIdentityHashMap.KeySet", "WeakIdentityHashMap.KeySpliterator",
                        "WeakIdentityHashMap.ValueIterator", "WeakIdentityHashMap.ValueSpliterator",
                        "WeakIdentityHashMap.Values", "WeakIdentityHashMap.WeakIdentityHashMapSpliterator",
                    ],
                    "core.aarch64" : ["AArch64CPUFeatureAccess", "AArch64FrameAccess"],
                    "core.allocationprofile" : [
                        "AllocationSite", "AllocationSite.1", "AllocationSite.Options", "AllocationSite.TeardownHook",
                        "AllocationSite_Options_OptionDescriptors", "AllocationSite_Options_OptionDescriptors.1",
                    ],
                    "core.amd64" : ["AMD64CPUFeatureAccess", "AMD64FrameAccess"],
                    "core.auximage" : [
                        "AbstractAuxiliaryImageProvider", "AuxiliaryImage", "AuxiliaryImageBuilder", "AuxiliaryImageCodeObserver",
                        "AuxiliaryImageFileHeader", "AuxiliaryImageHeader", "AuxiliaryImageHeapImpl",
                        "AuxiliaryImageLoader", "AuxiliaryImageMetadata", "PersistedContinuationSupport",
                        "PersistedContinuationSupport.FrameMap",
                        "PersistedContinuationSupport.FrameReferenceVisitor", "PosixLikeAuxiliaryImageProvider",
                        "UnsupportedAuxiliaryImageProvider",
                    ],
                    "core.bootstrap" : ["BootstrapMethodInfo", "BootstrapMethodInfo.ExceptionWrapper"],
                    "core.c" : [
                        "CCharPointerHolderImpl", "CCharPointerPointerHolderImpl", "CTypeConversionSupportImpl",
                        "CTypeConversionSupportImpl.1", "CTypeConversionSupportImpl.2", "CUnsigned",
                        "GlobalLongSupplier", "HostedNonmovableArray", "HostedNonmovableObjectArray",
                        "InitializeReservedRegistersPrologue", "NativeImageHeaderPreamble", "NonmovableArrays",
                        "ProjectHeaderFile", "Target_org_graalvm_nativeimage_c_function_CEntryPointLiteral",
                    ],
                    "core.c.function" : [
                        "CEntryPointNativeFunctions", "CEntryPointNativeFunctions.IsolatePointer",
                        "CEntryPointNativeFunctions.IsolateThreadPointer", "CEntryPointNativeFunctions.NameTransformation",
                        "GraalIsolateHeader",
                    ],
                    "core.c.struct" : ["CInterfaceLocationIdentity"],
                    "core.c.locale" : [
                        "LocaleCHelper", "LocaleCHelper.LocaleProps", "LocaleData", "LocaleDirectives", "LocaleSupport",
                        "LocaleSupport.LocaleAspect", "LocaleSupport.State",
                    ],
                    "core.classinitialization" : ["EnsureClassInitializedNode", "EnsureClassInitializedSnippets", "TypeReachedProvider"],
                    "core.code" : [
                        "AbstractRuntimeCodeInstaller", "AbstractRuntimeCodeInstaller.InstallCodeOperation",
                        "CodeCacheManagerMXBean", "CodeCachePoolMXBean", "CodeCachePoolMXBean.CodeAndDataPool",
                        "CodeCachePoolMXBean.NativeMetadataPool", "CodeInfoAccess",
                        "CodeInfoAccess.HasInstalledCode", "CodeInfoDecoder",
                        "CodeInfoDecoder.DummyValueInfoAllocator", "CodeInfoDecoder.FrameInfoCursor",
                        "CodeInfoDecoder.FrameInfoState", "CodeInfoDecoder.Options",
                        "CodeInfoDecoder.SingleShotFrameInfoQueryResultAllocator",
                        "CodeInfoDecoder.SingleShotValueInfoAllocator", "CodeInfoDecoderCounters",
                        "CodeInfoDecoder_Options_OptionDescriptors", "CodeInfoDecoder_Options_OptionDescriptors.1",
                        "CodeInfoEncoder", "CodeInfoEncoder.Counters", "CodeInfoEncoder.EncodedCodeInfo",
                        "CodeInfoEncoder.Encoders", "CodeInfoEncoder.Encoders.Member", "CodeInfoEncoder.Encodings",
                        "CodeInfoEncoder.IPData", "CodeInfoEncoder.Options", "CodeInfoEncoder.PreparedEncodedCodeInfo",
                        "CodeInfoEncoder_Options_OptionDescriptors", "CodeInfoEncoder_Options_OptionDescriptors.1",
                        "CodeInfoFormat", "CodeInfoPointer", "CodeInfoQueryResult", "CodeInfoTable",
                        "CodeInfoTable.InvalidateInstalledCodeOperation", "CodeInfoTable.Options", "CodeInfoTableCounters",
                        "CodeInfoTable_Options_OptionDescriptors", "CodeInfoTable_Options_OptionDescriptors.1",
                        "CodeInfoTether", "CodeInfoVerifier", "CodeInvalidationEpoch", "CollectingObjectReferenceVisitor",
                        "DeoptimizationSourcePositionDecoder", "DeoptimizationSourcePositionEncoder",
                        "DynamicMethodAddressResolutionHeapSupport", "FrameInfoDecoder", "FrameInfoDecoder.1",
                        "FrameInfoDecoder.CompressedFrameDecoderHelper", "FrameInfoDecoder.ConstantAccess",
                        "FrameInfoDecoder.FrameInfoQueryResultAllocator",
                        "FrameInfoDecoder.HeapBasedFrameInfoQueryResultAllocator",
                        "FrameInfoDecoder.HeapBasedValueInfoAllocator", "FrameInfoDecoder.ValueInfoAllocator",
                        "FrameInfoEncoder", "FrameInfoEncoder.1", "FrameInfoEncoder.CanonicalFrame", "FrameInfoEncoder.CompactFrameData",
                        "FrameInfoEncoder.CompressedFrameData", "FrameInfoEncoder.CompressedFrameInfoEncodingMetadata",
                        "FrameInfoEncoder.Customization", "FrameInfoEncoder.FrameData", "FrameInfoEncoder.FrameProfile",
                        "FrameInfoEncoder.FullFrameData", "FrameInfoEncoder.SourceFieldsFromImage",
                        "FrameInfoEncoder.ValueRetentionPolicy", "FrameInfoEncoder.ValueRetentionPolicy.1",
                        "FrameInfoQueryResult", "FrameInfoQueryResult.ValueInfo", "FrameInfoQueryResult.ValueType", "FrameInfoVerifier",
                        "FrameSourceInfo", "FrameSourceInfo.MethodFlags", "ImageCodeInfo", "MethodDescriptors", "SymbolPool",
                        "ImageCodeInfo.HeapBlobProfileSource", "ImageCodeInfo.HostedImageCodeInfo",
                        "ImageCodeInfoProvider", "ImageCodeInfoStorage", "InstalledCodeObserver",
                        "InstalledCodeObserver.Factory", "InstalledCodeObserverSupport",
                        "InstalledCodeObserverSupport.InstalledCodeObserverHandleAction", "InstantReferenceAdjuster",
                        "ReferenceAdjuster", "ReferenceAdjuster.1", "ReusableTypeReader",
                        "RuntimeCodeCache", "RuntimeCodeCache.CodeInfoVisitor",
                        "RuntimeCodeCache.CodeNotOnStackVerifier", "RuntimeCodeCache.Options",
                        "RuntimeCodeCache_Options_OptionDescriptors", "RuntimeCodeCache_Options_OptionDescriptors.1", "RuntimeCodeInfoAccess",
                        "RuntimeCodeInfoAccess.1", "RuntimeCodeInfoAccess.2",
                        "RuntimeCodeInfoAccess.NonmovableArrayAction", "RuntimeCodeInfoHistory", "RuntimeCodeInfoHistory.CodeCacheLogEntry",
                        "RuntimeCodeInfoMemory",
                        "RuntimeCodeInfoMemory.SizeCounters", "RuntimeCodeInstallation", "RuntimeCodeTableRoots",
                        "RuntimeMetadataDecoderImpl", "RuntimeMetadataDecoderImpl.MetadataAccessorImpl",
                        "RuntimeMetadataEncoding", "RuntimeMetadataEncoding.HeapBlobProfileSource",
                        "SimpleCodeInfoQueryResult", "UntetheredCodeInfoAccess",
                    ],
                    "core.collections" : [
                        "GrowableWordArray", "GrowableWordArrayAccess", "GrowableWordArrayAccess.Comparator",
                        "RingBuffer", "RingBuffer.Consumer",
                    ],
                    "core.compress" : [
                        "CompressedBlob", "CompressedBlobOptions", "CompressedBlobOptions.1",
                        "CompressedBlobOptions.2", "CompressedBlobOptions_OptionDescriptors",
                        "CompressedBlobOptions_OptionDescriptors.1", "HeapBlobMemory", "HeapBlobProfile",
                        "HeapBlobProfile.Recorder", "HeapBlobProfile.Source", "HeapBlobProfile.TearDownHook",
                        "OutlinedData", "OutlinedDataProvider", "XXH64", "Zstd", "ZstdDictionary",
                    ],
                    "core.config" : ["ObjectLayoutCompilerSupport", "ObjectLayoutCompilerSupport.1"],
                    "core.configure" : [
                        "ConditionalRuntimeValue", "ConfigurationFiles", "ConfigurationFiles.Options",
                    ],
                    "core.container" : [
                        "Container", "Container.State", "ContainerLibrary", "ContainerLibraryDirectives",
                        "OperatingSystem",
                    ],
                    "core.cpufeature" : [
                        "RuntimeCPUFeatureCheck", "RuntimeCPUFeatureCheckImpl", "RuntimeCPUFeatureCheckInitializer",
                    ],
                    "core.deopt" : [
                        "BaselineCompiledVirtualFrame", "DeoptEntryInfopoint", "DeoptReturnStack", "DeoptState", "DeoptState.1",
                        "DeoptimizationCounters", "DeoptimizationCounters.Options", "DeoptimizationRuntime", "DeoptimizationSlotPacking",
                        "DeoptimizationSlotPacking.1", "DeoptimizationSupport", "DeoptimizedBaselineCompiledFrame",
                        "DeoptimizedFrame", "DeoptimizedFrame.1", "DeoptimizedFrame.ConstantEntry", "DeoptimizedFrame.DeoptTargetTier",
                        "DeoptimizedFrame.EightByteConstantEntry", "DeoptimizedFrame.Entry", "DeoptimizedFrame.FourByteConstantEntry",
                        "DeoptimizedFrame.ObjectConstantEntry", "DeoptimizedFrame.RelockObjectData", "DeoptimizedFrame.ReturnAddress",
                        "DeoptimizedFrame.SavedBasePointer", "Deoptimizer", "Deoptimizer.1",
                        "Deoptimizer.2", "Deoptimizer.DeoptimizeFrameOperation", "Deoptimizer.EagerDeoptSourceFrameOperation",
                        "Deoptimizer.LazyDeoptStubSelectionRecorder", "Deoptimizer.TargetContent",
                        "Deoptimizer.InvalidatedFramesCollector", "Deoptimizer.Options", "Deoptimizer_Options_OptionDescriptors",
                        "Deoptimizer_Options_OptionDescriptors.1", "SubstrateInstalledCode",
                        "SubstrateInstalledCode.Factory", "SubstrateSpeculationLog", "SubstrateSpeculationLog.LogEntry",
                        "SubstrateSpeculationLog.SubstrateSpeculation", "VectorAPIDeoptimizationSupport",
                        "VectorAPIDeoptimizationSupport.PayloadLayout", "VirtualFrame",
                    ],
                    "core.g1.graal" : ["SubstrateG1WriteBarrierSnippets"],
                    "core.gc.shared" : [
                        "InitializeReservedRegistersForPossiblyUnattachedThread",
                        "InitializeReservedRegistersForUnattachedThread", "NativeGCDebugLevel",
                        "NativeGCGarbageCollectorMXBean", "NativeGCHeaderFiles", "NativeGCMXBeanSupport",
                        "NativeGCMemoryPoolMXBean", "NativeGCOptions", "NativeGCOptions.HostedArgumentsSupplier",
                        "NativeGCOptions.NativeGCArgumentsBuffer", "NativeGCOptions.NativeGCHostedOptionKey",
                        "NativeGCOptions.NativeGCRuntimeOptionKey", "NativeGCOptions.RuntimeArgumentsSupplier",
                        "NativeGCOptions_OptionDescriptors", "NativeGCOptions_OptionDescriptors.1",
                        "NativeGCStackWalker", "NativeGCStackWalker.CodeInfoCollector",
                        "NativeGCStackWalker.Collector", "NativeGCStackWalker.ContinuationStackFrameCollector",
                        "NativeGCStackWalker.ContinuationStackFrameCollectorData",
                        "NativeGCStackWalker.ThreadStackFrameCollector",
                        "NativeGCStackWalker.UseNativeGCAndContinuations", "NativeGCStructs",
                        "NativeGCStructs.CodeInfos", "NativeGCStructs.CodeInfosPerThread",
                        "NativeGCStructs.CodeInfosPointer", "NativeGCStructs.LastGCStatistics",
                        "NativeGCStructs.MemoryPoolUsage", "NativeGCStructs.MetaspaceStatistics",
                        "NativeGCStructs.StackFrame", "NativeGCStructs.StackFrames",
                        "NativeGCStructs.StackFramesPerThread", "NativeGCStructs.StackFramesPointer",
                        "NativeGCThreadTransitions", "NativeGCVMOperationSupport",
                        "NativeGCVMOperationSupport.NativeGCVMOperation",
                        "NativeGCVMOperationSupport.NativeGCVMOperationData",
                        "NativeGCVMOperationSupport.NativeGCVMOperationWrapper",
                        "NativeGCVMOperationSupport.NativeGCVMOperationWrapperData",
                        "Target_com_sun_management_GcInfo", "Target_com_sun_management_internal_GcInfoBuilder",
                        "UseNativeGC",
                    ],
                    "core.gc.shared.graal" : ["NativeGCAllocationSupport"],
                    "core.gc.shenandoah" : [
                        "ShenandoahCommittedMemoryProvider", "ShenandoahConstants", "ShenandoahGC",
                        "ShenandoahHeap", "ShenandoahHeap.DumpCurrentGCThreadName",
                        "ShenandoahHeap.DumpHeapSettingsAndGCInternalState", "ShenandoahHeap.DumpRegionInformation",
                        "ShenandoahHeapWalker", "ShenandoahImageHeapInfo", "ShenandoahMXBeanSupport",
                        "ShenandoahMemoryMXBean", "ShenandoahMetaspace", "ShenandoahObjectHeader",
                        "ShenandoahOptions", "ShenandoahOptions.ShenandoahHostedOptionKey",
                        "ShenandoahOptions.ShenandoahRuntimeOptionKey", "ShenandoahOptions_OptionDescriptors",
                        "ShenandoahOptions_OptionDescriptors.1", "ShenandoahPerfData",
                        "ShenandoahPerfData.ShenandoahCollectorPerfData",
                        "ShenandoahPerfData.ShenandoahGCCausesPerfData",
                        "ShenandoahPerfData.ShenandoahGenerationPerfData",
                        "ShenandoahPerfData.ShenandoahSpacePerfData", "ShenandoahPerfData.ShenandoahTLABPerfData",
                        "ShenandoahPinnedObjectSupport", "ShenandoahRegionType", "ShenandoahRegionType.Flags",
                        "ShenandoahRelatedMXBeans", "ShenandoahRuntimeCodeInfoGCSupport", "ShenandoahVMOperations",
                        "ShenandoahVMOperations.ShenandoahVMOperation", "Target_java_lang_Runtime",
                        "UseShenandoahGC",
                    ],
                    "core.gc.shenandoah.graal" : [
                        "ShenandoahAllocationSupport", "ShenandoahAllocationSupport.MetaspaceAllocationKind",
                        "ShenandoahBarrierSupport", "ShenandoahBitcodeBarrierSupport",
                    ],
                    "core.gc.shenandoah.nativelib" : [
                        "ShenandoahHeaderFiles", "ShenandoahLibrary", "ShenandoahLibraryDependencies",
                        "ShenandoahStructs", "ShenandoahStructs.ShenandoahHeapOptions",
                        "ShenandoahStructs.ShenandoahInitState", "ShenandoahStructs.ShenandoahInternalState",
                        "ShenandoahStructs.ShenandoahRegionBoundaries", "ShenandoahStructs.ShenandoahRegionInfo",
                    ],
                    "core.genscavenge" : [
                        "AbstractCollectionPolicy", "AbstractMemoryPoolMXBean", "AbstractSeq",
                        "AdaptiveCollectionPolicy", "AdaptiveCollectionPolicy2", "AdaptiveCollectionPolicy2Base",
                        "AdaptiveCollectionPolicy2Tunables", "AdaptivePaddedAverage", "AdaptiveWeightedAverage",
                        "AdaptiveWeightedAverageStruct", "AdaptiveWeightedAverageStruct.Data",
                        "AddressRangeCommittedMemoryProvider", "AddressRangeCommittedMemoryProvider.FreeListNode",
                        "AlignedChunkPartialUncommitter", "AlignedHeapChunk", "AlignedHeapChunk.Visitor",
                        "AlignedReadOnlyMemoryWalkerAccess", "AlignedWritableMemoryWalkerAccess",
                        "AuxiliaryImageHeap", "BasicCollectionPolicies", "BasicCollectionPolicies.BasicPolicy",
                        "BasicCollectionPolicies.BySpaceAndTime", "BasicCollectionPolicies.NeverCollect",
                        "BasicCollectionPolicies.OnlyCompletely", "BasicCollectionPolicies.OnlyIncrementally",
                        "ChunkBasedCommittedMemoryProvider", "ChunksAccounting", "CollectionPolicies",
                        "CollectionPolicy", "CompactingOldGeneration", "CompleteGarbageCollectorMXBean",
                        "CopyingOldGeneration", "DerivedReferenceUpdater", "DynamicCollectionPolicy",
                        "EdenAllocation", "EpsilonGarbageCollectorMXBean", "FillerObjectUtil", "GCAccounting",
                        "GCImpl", "GCImpl.1", "GCImpl.ChunkReleaser", "GCImpl.CollectionVMOperation",
                        "GCImpl.CollectionVMOperationData", "GCImpl.PrintGCSummaryOperation", "GCSampleRingBuffer",
                        "GenScavengeGCCause", "GenScavengeMemoryPoolMXBeans",
                        "GenScavengeMemoryPoolMXBeans.EdenMemoryPoolMXBean",
                        "GenScavengeMemoryPoolMXBeans.EpsilonMemoryPoolMXBean",
                        "GenScavengeMemoryPoolMXBeans.OldGenerationMemoryPoolMXBean",
                        "GenScavengeMemoryPoolMXBeans.SurvivorMemoryPoolMXBean", "Generation", "GreyObjectsWalker",
                        "GreyToBlackObjRefVisitor", "GreyToBlackObjRefVisitor.Counters",
                        "GreyToBlackObjRefVisitor.NoopCounters", "GreyToBlackObjRefVisitor.RealCounters",
                        "GreyToBlackObjectVisitor", "HeapAccounting", "HeapAccounting.HeapSizes", "HeapAllocation",
                        "HeapChunk", "HeapChunkAllocationException", "HeapChunkLogging", "HeapChunkProvider",
                        "HeapChunkVisitor", "HeapImpl", "HeapImpl.ClassListBuilderVisitor",
                        "HeapImpl.DumpChunkInfo", "HeapImpl.DumpGCPolicy", "HeapImpl.DumpHeapSettingsAndStatistics",
                        "HeapImpl.DumpHeapUsage", "HeapImpl.DumpImageHeapInfo", "HeapImpl.FoundAllHubsException",
                        "HeapImpl.ImageHeapChunkLogger", "HeapImplMemoryMXBean", "HeapParameters",
                        "HeapParameters.Configuration", "HeapVerifier", "HeapVerifier.ObjectReferenceVerifier",
                        "HeapVerifier.ObjectVerifier", "HeapVerifier.Occasion", "ImageHeapInfo",
                        "ImageHeapMemoryPoolMXBean", "ImageHeapWalker", "IncrementalGarbageCollectorMXBean",
                        "JfrGCEvents", "JfrGCHeapSummaryEvent", "LibGraalCollectionPolicy", "LinearLeastSquareFit",
                        "MarkStack", "MarkStack.Segment", "MemoryWalkerAccessBase", "MetaspaceMemoryPoolMXBean",
                        "NumberSeq", "ObjectHeaderImpl", "ObjectPromoter", "OldGeneration", "PinnedAllocation",
                        "PinnedObjectSupportImpl", "ProportionateSpacesPolicy", "RawSizeParameters",
                        "RawSizeParametersOnStackAccess", "ReciprocalLeastSquareFit", "ReferenceObjectProcessing",
                        "RuntimeCodeCacheReachabilityAnalyzer",
                        "RuntimeCodeCacheReachabilityAnalyzer.UnreachableObjectsException",
                        "RuntimeCodeCacheWalker", "RuntimeCodeInfoGCSupportImpl", "SerialAndEpsilonGCOptions",
                        "SerialAndEpsilonGCOptions_OptionDescriptors", "SerialGCOptions",
                        "SerialGCOptions_OptionDescriptors", "SizeParameters", "Space",
                        "SweepAndPromotePinnedChunkVisitor", "Target_java_lang_Runtime", "ThreadLocalAllocation",
                        "Timers", "TlabOptionCache", "TlabSupport", "TruncatedSeq", "UnalignedHeapChunk",
                        "UnalignedReadOnlyMemoryWalkerAccess", "UnalignedWritableMemoryWalkerAccess",
                        "UseSerialOrEpsilonGC", "YoungGeneration",
                    ],
                    "core.genscavenge.compacting" : [
                        "CompactingAlignedChunkAccess", "CompactingVisitor", "ObjectFixupVisitor", "ObjectMoveInfo",
                        "ObjectMoveInfo.Visitor", "ObjectRefFixupVisitor", "PlanningVisitor",
                        "RuntimeCodeCacheFixupWalker", "SweepingVisitor",
                    ],
                    "core.genscavenge.graal" : [
                        "BarrierSnippets", "BarrierSnippets.ArrayRangePostWriteBarrierLowering", "BarrierSnippets.PostWriteBarrierLowering",
                        "ForcedSerialPostWriteBarrier", "GenScavengeAllocationSnippets", "GenScavengeAllocationSupport", "GenScavengeRelatedMXBeans",
                        "SubstrateCardTableBarrierSet",
                    ],
                    "core.genscavenge.graal.nodes" : ["FormatArrayNode", "FormatObjectNode", "FormatPodNode", "FormatStoredContinuationNode"],
                    "core.genscavenge.metaspace" : ["ChunkedMetaspaceMemory", "MetaspaceImpl", "MetaspaceObjectAllocator"],
                    "core.genscavenge.remset" : [
                        "AlignedChunkRememberedSet", "BrickTable", "CardTable",
                        "CardTable.CardTableVerificationVisitor", "CardTableBarrier", "CardTableBasedRememberedSet",
                        "FirstObjectTable", "NoRememberedSet", "RememberedSet", "UnalignedChunkRememberedSet",
                    ],
                    "core.graal" : ["RuntimeCompilation"],
                    "core.graal.aarch64" : [
                        "AArch64InterpreterStubs", "AArch64InterpreterStubs.AArch64InterpreterAccessStubData",
                        "AArch64InterpreterStubs.InterpreterDataAArch64", "AArch64ReservedRegisters",
                        "SubstrateAArch64RegisterConfig", "SubstrateAArch64RegisterConfig.1",
                    ],
                    "core.graal.amd64" : [
                        "AMD64CGlobalDataIndirectLoadAddressOp", "AMD64LoadMethodRefConstantOp.AMD64PLTOffsetCodeAnnotation", "AMD64RawMemCopyOp",
                        "AMD64SafepointCheckOp", "SubstrateAMD64LoweringProvider.AMD64ArrayCopyLowering",
                        "SubstrateAMD64Backend.SubstrateAMD64ComputedIndirectCallOp", "SubstrateAMD64Backend.SubstrateAMD64LIRKindTool",
                        "SubstrateAMD64Backend.SubstrateAMD64NodeLIRBuilder", "SubstrateAMD64Backend.SubstrateAMD64VectorLIRGenerator",
                        "SubstrateAMD64Backend.SubstrateReferenceMapBuilderFactory",
                        "AMD64NativeImagePatcher", "AMD64NativePatchConsumerFactory", "AMD64NativePatchConsumerFactory.1",
                        "AMD64AddressLoweringAndMaskingByNodePhase", "AMD64CFIReturnOp", "AMD64CGlobalDataDirectLoadAddressOp", "AMD64CGlobalDataLoadAddressOp",
                        "AMD64CalleeSavedRegisters", "AMD64CalleeSavedRegisters.Mode", "AMD64CalleeSavedRegisters.StaticFeatureException",
                        "AMD64CalleeSavedRegisters.XMMSaverRestorer", "AMD64FarReturnOp", "AMD64ImageHeapAddressNode", "AMD64ImageHeapAddressOptimizationPhase",
                        "AMD64ImageHeapAddressOptimizationPhase.Options", "AMD64InterpreterStubs", "AMD64InterpreterStubs.AMD64InterpreterAccessStubData",
                        "AMD64InterpreterStubs.InterpreterDataAMD64", "AMD64InterpreterStubs.InterpreterEnterStubContext",
                        "AMD64InterpreterStubs.InterpreterEntryPointStubFrameContext", "AMD64InterpreterStubs.InterpreterFFMUpcallStubContext",
                        "AMD64InterpreterStubs.InterpreterJNIUpcallStubContext", "AMD64InterpreterStubs.InterpreterLeaveStubContext",
                        "AMD64InterpreterStubs.InterpreterNativeDowncallStubContext", "AMD64LoadLayeredMethodOffsetConstantOp", "AMD64LoadMethodRefConstantOp",
                        "AMD64MaskAddressOp", "AMD64MaskedAddressNode", "AMD64MemoryMaskingAndFencing", "AMD64MemoryMaskingAndFencing.Options",
                        "AMD64MemoryMaskingAndFencing_Options_OptionDescriptors", "AMD64MemoryMaskingAndFencing_Options_OptionDescriptors.1",
                        "AMD64ReservedRegisters", "AMD64ReturnOp", "AMD64ShadowStackOps",
                        "AMD64ShadowStackOps.OffSlotOp", "AMD64ShadowStackOps.PushBarrierOp", "AMD64ShadowStackOps.ReadShadowStackPointerOp",
                        "AMD64ShadowStackOps.ShadowStackUnwindOp", "AMD64ShadowStackOps.SwitchOp", "AMD64SoftwareCFISubstrateMacroAssembler",
                        "AMD64SubstrateSuitesCreator", "FramePointerPhase", "FramePointerPhase.1RbpFinder", "FramePointerPhase.ReloadFramePointerOp",
                        "FramePointerPhase.SpillFramePointerOp", "LoadUncompressedImageHeapConstantOp", "SubstrateAMD64AddressLowering",
                        "SubstrateAMD64ArrayCopySnippets", "SubstrateAMD64Backend", "SubstrateAMD64Backend.1", "SubstrateAMD64Backend.1StackSlotFinder",
                        "SubstrateAMD64Backend.DeadEndOp", "SubstrateAMD64Backend.TailCallSubstrateAMD64FrameContext",
                        "SubstrateAMD64Backend.DeoptEntryStubContext", "SubstrateAMD64Backend.DeoptExitStubContext",
                        "SubstrateAMD64Backend.SubstrateAMD64DirectCallOp", "SubstrateAMD64Backend.SubstrateAMD64FrameContext",
                        "SubstrateAMD64Backend.SubstrateAMD64FrameContext.DeoptStubTarget", "SubstrateAMD64Backend.SubstrateAMD64FrameMap",
                        "SubstrateAMD64Backend.SubstrateAMD64IndirectCallOp", "SubstrateAMD64Backend.SubstrateAMD64LIRGenerator",
                        "SubstrateAMD64Backend.SubstrateAMD64MoveFactory", "SubstrateAMD64Backend.SubstrateAMD64MoveFactory.LoadCompressedObjectConstantOp",
                        "SubstrateAMD64Backend.SubstrateAMD64RegisterAllocationConfig", "SubstrateAMD64Backend.SubstrateAMD64StrategySwitchOp",
                        "SubstrateAMD64Backend.SubstrateLIRGenerationResult", "SubstrateAMD64LoweringProvider", "SubstrateAMD64MacroAssembler",
                        "SubstrateAMD64RegisterConfig", "SubstrateAMD64RegisterConfig.1", "VerifyFramePointerPhase",
                    ],
                    "core.graal.code" : [
                        "CGlobalDataDirectReference", "CGlobalDataIndirectReference", "CGlobalDataReference",
                        "ExplicitCallingConvention", "InterpreterAccessStubData", "MethodRefCodeConstantPLTLoadUtil",
                        "MethodRefPLTOffsetCodeAnnotation", "NativeImagePatcher", "PatchConsumerFactory", "PatchConsumerFactory.HostedPatchConsumerFactory",
                        "PatchConsumerFactory.NativePatchConsumerFactory", "PendingExceptionStateHolder", "PendingExceptionStateSupport",
                        "PendingExceptionStateSupport.ObjectSlotSentinel", "PreparedSignature", "PreparedSignature.ArgumentAdaptation",
                        "SharedCompilationResult", "SubstrateBackend", "SubstrateBackend.1", "SubstrateBackend.InterpreterJNITrampolineData",
                        "SubstrateBackend.JNITrampolineCodeStart", "SubstrateBackend.SubstrateMarkId", "SubstrateBackendWithAssembler",
                        "SubstrateCallingConvention", "SubstrateCompilationIdentifier", "SubstrateCompilationResult", "SubstrateCompiledCode",
                        "SubstrateDataBuilder", "SubstrateDataBuilder.ObjectData", "SubstrateDebugInfoBuilder", "SubstrateFrameContextSupport",
                        "SubstrateFrameContextSupport.FrameContextWithTailCallTrampolines", "SubstrateFrameContextSupport.TailCallTrampolines",
                        "SubstrateLIRGenerator", "SubstrateMetaAccessExtensionProvider", "SubstrateNodeLIRBuilder",
                        "SubstratePlatformConfigurationProvider", "SubstrateRuntimeConstantBlindingPhase",
                    ],
                    "core.graal.copying" : ["RawMemCopyNode"],
                    "core.graal.jdk" : [
                        "SubstrateObjectCloneNode", "SubstrateObjectCloneWithExceptionNode",
                        "Plugin_SubstrateGenericArrayCopyCallNode_genericArraycopy",
                        "PluginReplacementNode_SubstrateGenericArrayCopyCallNode_genericArraycopy",
                        "SubstrateArraycopySnippets", "SubstrateArraycopySnippets.SubstrateGenericArrayCopyCallNode",
                        "SubstrateObjectCloneSnippets",
                    ],
                    "core.graal.lir" : [
                        "DeoptSourcePositionInfoOp",
                        "VerificationMarkerOp",
                    ],
                    "core.graal.meta" : [
                        "InterpreterExecutionOffsets", "KnownOffsets", "RuntimeConfiguration", "SharedCodeCacheProvider", "SharedConstantReflectionProvider",
                        "SharedRuntimeMethod", "SubstrateBasicLoweringProvider", "SubstrateForeignCallLinkage", "SubstrateForeignCallsProvider",
                        "SubstrateForeignCallsProvider.RegistrationVisitor", "SubstrateForeignCallsProvider.RuntimeCheckedForeignCall",
                        "SubstrateLoweringProvider", "SubstrateMemoryAccessProvider", "SubstrateRegisterConfig", "SubstrateRegisterConfig.ConfigKind",
                        "SubstrateReplacements", "SubstrateReplacements.1", "SubstrateReplacements.2", "SubstrateReplacements.Builder", "SubstrateReplacements.GraphMakerFactory",
                        "SubstrateSnippetReflectionProvider", "SubstrateStampProvider", "TypeCheckInfoProvider",
                    ],
                    "core.graal.nodes" : [
                        "CInterfaceWriteNode", "FieldOffsetNode", "InlinedInvokeArgumentsNode", "NewStoredContinuationNode",
                        "ReadExceptionObjectNode", "SubstrateReflectionGetCallerClassNode",
                        "PodSlotField", "SubstrateNarrowOopStamp.1",
                        "LoadMethodByIndexNode", "LoadOpenTypeWorldDispatchTableStartingOffset", "MethodOffsetToPointerNode",
                        "CGlobalDataLoadAddressNode", "ComputedIndirectCallTargetNode", "ComputedIndirectCallTargetNode.Computation",
                        "ComputedIndirectCallTargetNode.FieldLoad", "ComputedIndirectCallTargetNode.FieldLoadIfZero", "DirectCallEntryMethodCallTargetNode",
                        "ReadReservedRegisterFixedNode",
                        "CInterfaceReadNode", "DeoptSourcePositionInfoNode", "FloatingWordCastNode", "LoweredDeadEndNode", "NewPodInstanceNode",
                        "NewPodInstanceNode.Options", "NewPodInstanceNode_Options_OptionDescriptors", "NewPodInstanceNode_Options_OptionDescriptors.1",
                        "ReadCallerStackPointerNode", "ReadReservedRegisterFloatingNode", "ReadShadowStackPointerNode", "ShadowStackOffSlotNode",
                        "ShadowStackPushBarrierNode", "ShadowStackSwitchNode", "ShadowStackUnwindNode", "SubstrateAtomicReadAndAddNode",
                        "SubstrateAtomicReadAndWriteNode", "SubstrateCompareAndSwapNode", "SubstrateCompressionNode", "SubstrateCompressionNode.1", "SubstrateFieldLocationIdentity",
                        "SubstrateNarrowOopStamp", "SubstrateUnsafeCompareAndExchangeNode", "SubstrateUnsafeCompareAndSwapNode", "ThrowBytecodeExceptionNode",
                        "VaListInitializationNode", "VaListNextArgNode", "VirtualPodNode", "WriteCodeBaseNode", "WriteCurrentVMThreadNode", "WriteHeapBaseNode",
                        "WriteStackPointerNode",
                    ],
                    "core.graal.riscv64" : ["RISCV64ReservedRegisters"],
                    "core.graal.phases" : [
                        "CollectDeoptimizationSourcePositionsPhase", "DeadStoreRemovalPhase", "OptimizeExceptionPathsPhase", "RemoveUnwindPhase",
                        "RemoveUnwindPhase.WorklistEntry", "SubstrateSafepointInsertionPhase",
                    ],
                    "core.graal.snippets" : [
                        "NonSnippetLowerings", "NonSnippetLowerings.GetClassLowering", "NonSnippetLowerings.InvokeLowering",
                        "NonSnippetLowerings.ExceptionLowering", "NonSnippetLowerings.BytecodeExceptionLowering", "NonSnippetLowerings.ThrowBytecodeExceptionLowering",
                        "NonSnippetLowerings.LoadMethodLowering", "NonSnippetLowerings.LoadMethodTool",
                        "ArithmeticSnippets", "CEntryPointSnippets", "CEntryPointSnippets.RuntimeSupportImpl", "CFunctionSnippets", "DeoptHostedSnippets",
                        "DeoptTestSnippets", "EarlyProcessWideState", "ExceptionSnippets", "ExceptionSnippets.LoadExceptionObjectLowering",
                        "ExceptionSnippets.UnwindLowering", "GCAllocationSupport", "InsertStackOverflowCheckPhase",
                        "NodeLoweringProvider", "OpenTypeWorldDispatchTableSnippets", "OpenTypeWorldSnippets", "SafeSignedDivNode", "SafeSignedRemNode",
                        "SafeUnsignedDivNode", "SafeUnsignedRemNode", "SafepointSnippets", "SafepointSnippets.SafepointLowering", "StackOverflowCheckImpl", "StackOverflowCheckNode",
                        "StackOverflowCheckSnippets", "StackOverflowCheckSnippets.StackOverflowCheckLowering", "SubstrateAllocationSnippets",
                        "SubstrateAllocationSnippets.AllocationCounterProvider", "SubstrateAllocationSnippets.Templates",
                        "SubstrateAllocationSnippets.Templates.NewInstanceLowering", "SubstrateAllocationSnippets.Templates.NewStoredContinuationLowering",
                        "SubstrateAllocationSnippets.Templates.NewArrayLowering", "SubstrateAllocationSnippets.Templates.NewMultiArrayLowering",
                        "SubstrateAllocationSnippets.Templates.NewMultiArrayWithExceptionLowering", "SubstrateAllocationSnippets.Templates.DynamicNewInstanceLowering",
                        "SubstrateAllocationSnippets.Templates.DynamicNewInstanceWithExceptionLowering", "SubstrateAllocationSnippets.Templates.DynamicNewArrayLowering",
                        "SubstrateAllocationSnippets.Templates.DynamicNewArrayWithExceptionLowering", "SubstrateAllocationSnippets.Templates.ValidateNewInstanceClassLowering",
                        "SubstrateAllocationSnippets.Templates.NewPodInstanceLowering",
                        "OpenTypeWorldSnippets.InstanceOfLowering", "OpenTypeWorldSnippets.InstanceOfDynamicLowering", "OpenTypeWorldSnippets.ClassIsAssignableFromLowering",
                        "SubstrateIntrinsics", "SubstrateIntrinsics.Any", "SubstrateTemplates", "TypeSnippets", "TypeSnippets.Hints",
                        "TypeSnippets.InstanceOfLowering", "TypeSnippets.InstanceOfDynamicLowering", "TypeSnippets.ClassIsAssignableFromLowering",
                        "SubstrateSharedGraphBuilderPlugins", "SubstrateSharedGraphBuilderPlugins.IntrinsicOnlyInvocationPlugin",
                        "SubstrateSharedGraphBuilderPlugins.1", "SubstrateSharedGraphBuilderPlugins.2", "SubstrateSharedGraphBuilderPlugins.3",
                        "SubstrateSharedGraphBuilderPlugins.4", "SubstrateSharedGraphBuilderPlugins.5", "SubstrateSharedGraphBuilderPlugins.6",
                        "SubstrateSharedGraphBuilderPlugins.7", "SubstrateSharedGraphBuilderPlugins.8",
                    ],
                    "core.graal.snippets.aarch64" : ["AArch64ArithmeticSnippets", "PosixAArch64VaListSnippets"],
                    "core.graal.snippets.amd64" : ["AMD64ArithmeticSnippets", "PosixAMD64VaListSnippets"],
                    "core.graal.snippets.riscv64" : ["PosixRISCV64VaListSnippets", "RISCV64ArithmeticSnippets"],
                    "core.graal.stackvalue" : [
                        "AbstractStackValueNode", "LateStackValueNode", "LoweredStackValueNode", "LoweredStackValueNode.StackSlotHolder", "StackValueNode",
                        "StackValueNode.StackSlotIdentity", "StackValueRecursionDepthPhase", "StackValueSlotAssignmentPhase",
                        "StackValueSlotAssignmentPhase.RecursionAwareStackSlotIdentity", "StackValueSnippets",
                    ],
                    "core.graal.thread" : [
                        "AddressOfVMThreadLocalNode", "CompareAndSetVMThreadLocalNode",
                        "LoadVMThreadLocalNode", "StoreVMThreadLocalNode", "VMThreadLocalAccess",
                    ],
                    "core.graal.word" : [
                        "DynamicHubAccess", "SubstrateOperation", "SubstrateOperation.SubstrateOpcode", "SubstrateWordTypes",
                    ],
                    "core.handles" : [
                        "ObjectHandlesImpl", "ObjectHandlesImpl.HandleWeakReference", "ObjectHandlesSupportImpl",
                        "PinnedPrimitiveArrayViewSupportImpl",
                        "PinnedPrimitiveArrayViewSupportImpl.PinnedPrimitiveElementArrayReferenceImpl",
                    ],
                    "core.heap" : [
                        "CodeReferenceMapEncoder", "SubstrateReferenceMapBuilder",
                        "AbstractMXBean", "AbstractMemoryMXBean", "AbstractNonHeapMemoryPoolMXBean",
                        "AbstractPinnedObjectSupport", "AbstractPinnedObjectSupport.PinnedObjectImpl",
                        "CodeReferenceMapDecoder", "CodeReferenceMapFormat", "DerivedReferenceSupport",
                        "DynamicHeapSizeManager", "ExcludeFromReferenceMap", "ExcludeFromReferenceMap.Always",
                        "InstanceReferenceMapEncoder", "NoAllocationVerifier", "OutOfMemoryUtil", "PhysicalMemory",
                        "ReferenceMapEncoder", "ReferenceMapEncoder.Input", "ReferenceMapEncoder.OffsetIterator",
                        "SubstrateReferenceMap", "SubstrateReferenceMap.SubstrateReferenceMapOffsetIterator",
                        "PlatformPhysicalMemorySupport", "ReferenceAccess", "ReferenceAccessImpl",
                        "ReferenceHandler", "ReferenceHandlerThread", "ReferenceInternals",
                        "RuntimeCodeCacheCleaner", "StoredContinuationAccess", "SuspendSerialGCMaxHeapSize",
                        "StoredContinuationAccess.ContinuationStackFrameVisitor",
                        "StoredContinuationAccess.ContinuationStackFrameVisitorData",
                        "SubstrateMemoryManagerMXBean", "Target_java_lang_ref_Cleaner",
                        "Target_java_lang_ref_Cleaner_Cleanable", "Target_java_lang_ref_PhantomReference",
                        "Target_java_lang_ref_Reference", "Target_java_lang_ref_ReferenceQueue",
                        "Target_java_lang_ref_Reference_ReferenceHandler", "Target_java_lang_ref_SoftReference",
                        "Target_jdk_internal_ref_Cleaner", "Target_jdk_internal_ref_CleanerFactory",
                        "Target_jdk_internal_ref_CleanerImpl", "Target_jdk_internal_ref_CleanerImpl_CleanableList",
                        "Target_jdk_internal_ref_CleanerImpl_CleanableList_Node",
                        "Target_jdk_internal_ref_PhantomCleanable", "UninterruptibleObjectReferenceVisitor",
                        "UninterruptibleObjectVisitor", "VMOperationInfo", "VMOperationInfos",
                        "VMOperationInfos.VMOperationKey",
                    ],
                    "core.heap.dump" : [
                        "DumpHeapReport", "HProfSubRecord", "HProfTopLevelRecord", "HProfType",
                        "HeapDumpMetadata", "HeapDumpMetadata.ClassInfo", "HeapDumpMetadata.ClassInfoAccess",
                        "HeapDumpMetadata.ComputeHubDataVisitor", "HeapDumpMetadata.FieldInfo",
                        "HeapDumpMetadata.FieldInfoAccess", "HeapDumpMetadata.FieldInfoPointer",
                        "HeapDumpMetadata.FieldName", "HeapDumpMetadata.FieldNameAccess",
                        "HeapDumpMetadata.FieldNamePointer", "HeapDumpMetadata.HeapDumpEncodedData",
                        "HeapDumpStartupHook", "HeapDumpSupportImpl", "HeapDumpSupportImpl.HeapDumpOperation",
                        "HeapDumpSupportImpl.HeapDumpVMOperationData", "HeapDumpTeardownHook", "HeapDumpWriter",
                        "HeapDumpWriter.1", "HeapDumpWriter.CodeMetadataVisitor", "HeapDumpWriter.DumpObjectsVisitor",
                        "HeapDumpWriter.DumpStackFrameVisitor", "HeapDumpWriter.HeapDumpError", "HeapDumpWriter.HeapDumpException",
                        "HeapDumpWriter.ThreadLocalsVisitor", "HeapDumpWriter.UnknownClass", "HeapDumping",
                    ],
                    "core.hub" : [
                        "DynamicHubUtils", "DynamicHubUtils.TypeCheckData", "ImageDynamicHubMetadata", "ImageReflectionMetadata",
                        "ImageReflectionMetadataEncoding", "InteriorObjRefWalker", "InteriorObjRefWalker.1",
                        "PackedMetadataEncoding", "PredefinedClassesSupport", "PredefinedClassesSupport.Options",
                        "RuntimeClassLoading", "RuntimeClassLoading.NoClassLoadingThread", "RuntimeClassLoading.NoRuntimeClassLoading",
                        "RuntimeClassLoading.Options", "RuntimeClassLoading.Options.1",
                        "RuntimeClassLoading.VerifyMode", "RuntimeClassLoading.WithRuntimeClassLoading",
                        "RuntimeClassLoading_Options_OptionDescriptors",
                        "RuntimeInstanceReferenceMapSupport", "RuntimeInstanceReferenceMapSupport.MarkInheritedFieldsInBitmapVisitor",
                        "RuntimeInstanceReferenceMapSupport.ReferenceMapHolder", "RuntimeDynamicHubMetadata", "RuntimeReflectionMetadata",
                        "Target_jdk_internal_reflect_MethodHandleAccessorFactory",
                        "Target_jdk_internal_reflect_ReflectionFactory",
                    ],
                    "core.hub.crema" : [
                        "CremaResolvedJavaField", "CremaResolvedJavaMethod", "CremaResolvedJavaRecordComponent",
                        "CremaResolvedJavaType", "CremaSupport",
                    ],
                    "core.hub.registry" : [
                        "AOTClassRegistry", "AbstractClassRegistry", "AbstractClassRegistry.InterpreterJNIIdMaps",
                        "AbstractRuntimeClassRegistry", "AbstractRuntimeClassRegistry.Placeholder", "AbstractRuntimeClassRegistry.ResolvedSuperTypes",
                        "BootClassRegistry", "BootClassRegistry.Options", "ClassLoadingSupportImpl", "ClassLoadingSupportImpl.1", "ClassRegistries",
                        "ClassRegistries.1", "ClassRegistries.ClassRegistryComputer",
                        "ClassRegistries.IgnoresClassLoader", "ClassRegistries.RespectsClassLoader",
                        "ClassRegistries.WeakSelfComputer", "ImageSymbolSet", "SVMSymbols", "SVMSymbols.SVMTypes",
                        "SymbolsSupport", "Target_com_oracle_svm_core_hub_registry_SymbolsSupport",
                        "Target_com_oracle_svm_espresso_classfile_descriptors_Symbols",
                        "Target_com_oracle_svm_espresso_classfile_descriptors_SymbolsImpl", "TypeIDs", "UserDefinedClassRegistry",
                        "Util_com_oracle_svm_espresso_classfile_descriptors_SymbolsImpl",
                    ],
                    "core.identityhashcode" : ["IdentityHashCodeSupport", "SubstrateIdentityHashCodeNode", "SubstrateIdentityHashCodeSnippets"],
                    "core.image" : [
                        "DisallowedImageHeapObjects", "DisallowedImageHeapObjects.DisallowedObjectReporter",
                        "DisallowedImageHeapObjects.Violation",
                    ],
                    "core.imagelayer" : ["ImageLayerBuildingSupport"],
                    "core.interpreter" : [
                        "InterpreterEnterStub", "InterpreterEnterStub.Kind", "InterpreterForeignFunctionsSupport",
                        "InterpreterForeignFunctionsSupport.ForeignDowncallPlan",
                        "InterpreterForeignFunctionsSupport.ForeignUpcallData",
                        "InterpreterForeignFunctionsSupport.ForeignUpcallPlan", "InterpreterFrameSourceInfo",
                        "InterpreterJNIFieldIds", "InterpreterJNIFieldIds.InterpreterJNIStaticFieldId",
                        "InterpreterJNIMethodIds", "InterpreterJNIMethodIds.InterpreterJNIMethodId",
                        "InterpreterJNIUpcallStub", "InterpreterSupport", "InterpreterSupport.InterpretedFrameData",
                        "InterpreterSupport.StackWalkState",
                    ],
                    "core.invoke" : [
                        "MethodHandleIntrinsic", "MethodHandleUtils", "MethodHandleUtils.1", "ResolvedMember",
                        "Target_java_lang_invoke_MemberName", "Target_java_lang_invoke_MemberName_Factory",
                    ],
                    "core.jdk" : [
                        "JVMCISubstitutions", "Target_jdk_vm_ci_amd64_AMD64", "Target_jdk_vm_ci_services_Services",
                        # Recompute offsets stored by updaters initialized in the guest.
                        "AtomicFieldUpdaterAccessCheck",
                        "Target_java_util_concurrent_atomic_AtomicIntegerFieldUpdater_AtomicIntegerFieldUpdaterImpl",
                        "Target_java_util_concurrent_atomic_AtomicLongFieldUpdater_CASUpdater",
                        "Target_java_util_concurrent_atomic_AtomicReferenceFieldUpdater_AtomicReferenceFieldUpdaterImpl",
                        "BootLoaderClassPathSupport", "BootLoaderClassPathSupport.ClassFileBytes", "BootLoaderPackageAccess",
                        "FileSystemProvidersInitializedAtBuildTime", "Target_java_util_Properties",
                        # Resolve modules supplied on the runtime module path in the image's VM.
                        "ModuleBootstrapSubstitutionsSupport", "ModuleLayerSubstitutionsSupport", "ResourceBasedModuleReaderSupport",
                        "RuntimeBootModuleLayerStartupHook", "RuntimeBootModuleLayerSupport",
                        "RuntimeBootModuleLayerSupport.MapBackedModuleFinder", "RuntimeBootModuleLayerSupport.PatchedModuleClass",
                        "Target_java_lang_ModuleLayer", "Target_java_lang_module_ResolvedModule",
                        "Target_jdk_internal_access_JavaAWTAccess", "Target_jdk_internal_access_JavaIOAccess",
                        "Target_jdk_internal_access_JavaLangAccess", "Target_jdk_internal_access_SharedSecrets",
                        "Target_jdk_internal_module_DefaultRoots", "Target_jdk_internal_module_ModuleBootstrap",
                        "Target_jdk_internal_module_ModuleLoaderMap", "Target_jdk_internal_module_SystemModuleFinders",
                        "Target_jdk_internal_module_ModulePatcher",
                        "Target_jdk_internal_module_ModulePatcher_PatchedModuleReader",
                        "Target_jdk_internal_module_ModuleReferences_JarModuleReader", "Target_jdk_internal_module_ModuleReferences_SafeCloseModuleReader",
                        "BacktraceDecoder", "BacktraceHolder", "BacktraceVisitor", "BacktraceVisitor.CapturedException", "BuildStackTraceVisitor",
                        "BuiltinClassLoaderSubstitutionsSupport", "ClassLoaderHelper", "ClassValueSupport",
                        "DirectByteBufferUtil", "DirectMemoryAccessors", "ForeignDisabled",
                        "ForeignDisabledSubstitutions", "GetCallerClassVisitor",
                        "GetLatestUserDefinedClassLoaderVisitor", "GuestStagingDependencyBridgeImpl",
                        "HasWarnMethod", "JDKUtils", "JNIPlatformNativeLibrarySupport",
                        "JNIPlatformNativeLibrarySupport.InitializeEncodingFunctionPointer", "JRTSupport",
                        "JRTSupport.1", "JRTSupport.2", "JRTSupport.JRTDisabled", "JRTSupport.JRTEnabled",
                        "JRTSupport.Options", "JRTURLConnection", "JavaIOClassCacheAbsent",
                        "JavaIOClassCachePresent", "JavaNetSubstitutions", "JavaNetSubstitutions.1",
                        "JavaNetSubstitutions.JRTURLStreamHandler", "Jvm", "LayeredSecurityProvidersSupport",
                        "LoadAverageSupport", "ModuleNative", "NativeLibraries", "NativeLibrarySupport",
                        "NativeLibrarySupport.LibraryInitializer", "NoSignalHandlerSupport", "OpenJDK", "OracleJDK",
                        "OracleJDK.Target", "PageAlignDirectMemoryAccessors", "PlatformHasClass",
                        "PlatformNativeLibrarySupport", "PlatformNativeLibrarySupport.NativeLibrary",
                        "RandomAccessors", "RandomAccessors.1", "ResourceLoaderIdComputer", "ResourceLoaderKeys",
                        "ResourceLoaderKeys.Hosted", "Resources", "Resources.FlatModuleResourceKey",
                        "Resources.HeapBlobProfileSource", "Resources.LoaderModuleResourceKey",
                        "Resources.ModuleResourceKey", "Resources.RequestedPattern",
                        "Resources.ResourceMetadataKey", "ResourcesHelper", "RuntimeSecurityProvidersSupport",
                        "SecurityProvidersInitializedAtRunTime", "SignalHandlerSupport", "SimdSortLibrary",
                        "SimdSortSupport", "SimdSortSupport.1", "SimdSortSupport.Variant",
                        "SplittableRandomAccessors", "StackTraceBuilder", "StackTraceUtils",
                        "StackTraceUtils.GetStackTraceOperation", "StackWalkerGetCallerClassVisitor",
                        "StackWalkerUtil", "StopDispatcherThread", "SystemPropertiesSupport",
                        "SystemPropertiesSupport.LazySystemProperty", "Target_com_oracle_svm_shared_util_VMError",
                        "Target_java_io_ClassCache", "Target_java_io_FileDescriptor_JNI",
                        "Target_java_io_FileInputStream_JNI", "Target_java_io_FileOutputStream_JNI",
                        "Target_java_io_ObjectStreamClass", "Target_java_io_ObjectStreamClass_Caches",
                        "Target_java_lang_AssertionStatusDirectives", "Target_java_lang_Byte",
                        "Target_java_lang_Character", "Target_java_lang_ClassLoader", "Target_java_lang_ClassValue",
                        "Target_java_lang_Enum", "Target_java_lang_Integer", "Target_java_lang_Module",
                        "Target_java_lang_Module_ReflectionData", "Target_java_lang_NamedPackage",
                        "Target_java_lang_NullPointerException", "Target_java_lang_Object",
                        "Target_java_lang_Runtime", "Target_java_lang_Short", "Target_java_lang_Shutdown",
                        "Target_java_lang_StackFrameInfo", "Target_java_lang_StackStreamFactory",
                        "Target_java_lang_StackTraceElement", "Target_java_lang_StackWalker",
                        "Target_java_lang_StackWalker.1",
                        "Target_java_lang_StackWalker.AbstractStackFrameSpliterator",
                        "Target_java_lang_StackWalker.ContinuationSpliterator",
                        "Target_java_lang_StackWalker.StackFrameImpl",
                        "Target_java_lang_StackWalker.StackFrameSpliterator", "Target_java_lang_String",
                        "Target_java_lang_StringLatin1", "Target_java_lang_StringUTF16", "Target_java_lang_System",
                        "Target_java_lang_Throwable", "Target_java_lang_WeakPairMap",
                        "Target_java_lang_foreign_MemorySegment", "Target_java_lang_reflect_Array",
                        "Target_java_net_URL", "Target_java_net_URLClassLoader",
                        "Target_java_net_URL_DefaultFactory", "Target_java_net_URL_WithRuntimeClassLoading",
                        "Target_java_nio_DirectByteBuffer", "Target_java_util_DualPivotQuicksort_PartitionOperation",
                        "Target_java_util_DualPivotQuicksort_SortOperation", "Target_java_util_SplittableRandom",
                        "Target_java_util_zip_ZipFile_Source", "Target_java_util_zip_ZipFile_Source_Key",
                        "Target_jdk_internal_jimage_BasicImageReader",
                        "Target_jdk_internal_jimage_ImageLocation_JRTEnabled",
                        "Target_jdk_internal_jimage_ImageReader",
                        "Target_jdk_internal_jimage_ImageReaderFactory_JRTEnabled",
                        "Target_jdk_internal_jimage_ImageReader_JRTEnabled",
                        "Target_jdk_internal_jimage_ImageReader_SharedImageReader_JRTEnabled",
                        "Target_jdk_internal_jimage_NativeImageBuffer",
                        "Target_jdk_internal_jrtfs_JrtFileSystemProvider_BuildTime",
                        "Target_jdk_internal_jrtfs_JrtFileSystemProvider_JRTDisabled",
                        "Target_jdk_internal_loader_BootLoader", "Target_jdk_internal_loader_BuiltinClassLoader",
                        "Target_jdk_internal_loader_BuiltinClassLoader.NewConcurrentHashMap",
                        "Target_jdk_internal_loader_BuiltinClassLoader_LoadedModule",
                        "Target_jdk_internal_loader_ClassLoaderHelper", "Target_jdk_internal_loader_ClassLoaders",
                        "Target_jdk_internal_loader_NativeLibraries_IgnoresClassLoader",
                        "Target_jdk_internal_loader_NativeLibraries_NativeLibraryContext",
                        "Target_jdk_internal_loader_NativeLibraries_RespectsClassLoader",
                        "Target_jdk_internal_loader_NativeLibrary",
                        "Target_jdk_internal_loader_RawNativeLibraries_RawNativeLibraryImpl",
                        "Target_jdk_internal_loader_Resource", "Target_jdk_internal_loader_URLClassPath",
                        "Target_java_lang_runtime_SwitchBootstraps", "Target_jdk_internal_misc_PreviewFeatures", "Target_jdk_internal_misc_Signal", "Target_jdk_internal_misc_Signal.Constants",
                        "Target_jdk_internal_misc_Unsafe_Core", "Target_jdk_internal_misc_VM",
                        "Target_jdk_internal_module_SystemModuleFinders_SystemImage_JRTDisabled",
                        "Target_jdk_internal_module_SystemModuleFinders_SystemImage_JRTEnabled",
                        "Target_jdk_internal_platform_CgroupMetrics",
                        "Target_jdk_internal_platform_CgroupSubsystemFactory",
                        "Target_jdk_internal_platform_cgroupv1_CgroupV1Subsystem",
                        "Target_jdk_internal_platform_cgroupv2_CgroupV2Subsystem",
                        "Target_jdk_internal_reflect_Reflection", "Target_jdk_internal_util_StaticProperty",
                        "Target_sun_net_www_protocol_jrt_Handler", "Target_sun_security_ssl_TrustStoreManager",
                        "Target_sun_security_ssl_TrustStoreManager_TrustAnchorManager",
                        "Target_sun_security_ssl_TrustStoreManager_TrustStoreDescriptor",
                        "ThrowableStackTraceFieldValueTransformer", "TrustStoreManagerSupport",
                        "URLProtocolsSupport", "UninterruptibleUtils", "UninterruptibleUtils.CharReplacer",
                        "UninterruptibleUtils.ReplaceDotWithSlash", "UninterruptibleUtils.String",
                        "UnsupportedFeatureError", "UserSystemProperty", "Util_java_lang_Shutdown",
                        "Util_java_lang_reflect_Array", "VMErrorSubstitutions", "ZLib",
                    ],
                    "core.jdk.buildtimeinit" : [
                        "Target_java_io_FileSystem_BuildTime", "Target_java_io_UnixFileSystem_BuildTime",
                        "Target_sun_nio_fs_UnixFileSystem_BuildTime", "Target_sun_nio_fs_UnixFileSystemProvider_BuildTime",
                        "Target_sun_nio_fs_UnixPath_BuildTime", "UnixFileSystemAccessors", "UserDirAccessors",
                    ],
                    "core.jdk.localization" : [
                        "BundleContentSubstitutedLocalizationSupport",
                        "BundleContentSubstitutedLocalizationSupport.BundleContentsGetter", "BundleSerializationUtils",
                        "BundleSerializationUtils.SerializedContent", "DefaultCharsetSingleton", "LocalizationSupport",
                    ],
                    "core.jdk.localization.bundles" : ["DelayedBundle", "ExtractedBundle", "StoredBundle"],
                    "core.jdk.localization.substitutions" : [
                        "InternalLocaleBuilderUtil", "ParallelListResourceBundleSupport", "ResourceBundleMissingRegistrationSupport",
                        "Target_java_nio_charset_Charset", "Target_java_text_BreakIterator",
                        "Target_java_util_ListResourceBundle_SubstituteLoadLookup",
                        "Target_java_util_ResourceBundle", "Target_java_util_ResourceBundle.1",
                        "Target_java_util_ResourceBundle.2", "Target_java_util_ResourceBundle_1",
                        "Target_java_util_ResourceBundle_Control", "Target_java_util_ResourceBundle_Control_Cache",
                        "Target_sun_util_locale_InternalLocaleBuilder", "Target_sun_util_resources_Bundles",
                        "Target_sun_util_resources_OpenListResourceBundle_SubstituteLoadLookup",
                        "Target_sun_util_resources_ParallelListResourceBundle_SubstituteLoadLookup",
                        "Util_java_text_BreakIterator",
                    ],
                    "core.jdk.localization.substitutions.modes" : ["ResourceBundlesAtBuildTime", "SubstituteLoadLookup"],
                    "core.jdk.management" : [
                        "JmxClientNotIncluded", "JmxIncluded", "ManagementSupport",
                        "ManagementSupport.JdkManagementJfrModulePresent", "ManagementSupport.MXBeans",
                        "ManagementSupport.PlatformManagedObjectSupplier", "SubstrateClassLoadingMXBean",
                        "SubstrateCompilationMXBean", "SubstrateRuntimeMXBean", "SubstrateThreadMXBean",
                        "Target_com_sun_management_internal_OperatingSystemImpl", "Target_java_lang_management_ManagementFactory",
                        "Target_jdk_management_jfr_FlightRecorderMXBeanImpl", "Target_sun_management_BaseOperatingSystemImpl",
                        "Target_sun_management_ManagementFactoryHelper", "VMManagementBean",
                    ],
                    "core.jdk.proxy" : [
                        "DynamicProxyRegistry", "Target_java_lang_reflect_Proxy",
                        "Target_jdk_internal_loader_AbstractClassLoaderValue_Sub",
                        "Target_jdk_internal_loader_ClassLoaderValue",
                    ],
                    "core.jdk.resources" : [
                        "MissingResourceRegistrationError", "MissingResourceRegistrationUtils",
                        "NativeImageResourceFileSystemUtil", "NativeImageResourceFileSystemUtil.RootedResourcePath",
                        "ResourceExceptionEntry", "ResourceStorageEntry", "ResourceStorageEntryBase",
                        "ResourceURLConnection", "Target_jdk_nio_zipfs_ZipUtils",
                    ],
                    "core.jdk.resources.CompressedGlobTrie" : [
                        "CompressedGlobTrie", "CompressedGlobTrie.1", "CompressedGlobTrie.CompressedGlobTrieBuilder",
                        "CompressedGlobTrie.GlobWithInfo", "CompressedGlobTrie.MatchedNode",
                        "CompressedGlobTrie.SquashedParts", "DoubleStarNode", "GlobTrieNode", "LiteralNode",
                        "StarTrieNode",
                    ],
                    "core.jdk.runtimeinit" : [
                        "Target_java_security_Security", "Target_java_security_Security_SecPropLoader",
                        "Target_javax_crypto_JceSecurity", "Target_sun_security_jca_ProviderConfig",
                        "Target_sun_security_jca_ProviderList",
                    ],
                    "core.jdk.strings" : [
                        "HalfSipHash", "ImageInternedStrings", "RuntimeInternedStrings", "RuntimeInternedStrings.Key",
                        "RuntimeInternedStrings.StrongKey", "RuntimeInternedStrings.WeakKey", "StringInternSupport",
                    ],
                    "core.jdk.xml" : [
                        "JavaXmlModulePresent", "JdkCatalogSupplier", "Target_javax_xml_catalog_Catalog",
                        "Target_javax_xml_catalog_CatalogImpl", "Target_javax_xml_parsers_SAXParser",
                        "Target_jdk_xml_internal_JdkXmlConfig_CatalogHolder",
                    ],
                    "core.jfr" : ["HasJfrSupport", "JfrGCWhen", "JfrGCWhenSerializer", "JfrSerializer", "JfrTicks"],
                    "core.jfr.events" : [
                        "AllocationRequiringGCEvent", "ExecuteVMOperationEvent", "JavaMonitorEnterEvent",
                        "JavaMonitorInflateEvent", "JavaMonitorWaitEvent", "SafepointBeginEvent", "SafepointEndEvent",
                        "ShutdownEvent", "SystemGCEvent", "ThreadParkEvent",
                    ],
                    "core.jfr.sampler" : [
                        "AbstractJfrExecutionSampler", "JfrExecutionSampler", "JfrRecurringCallbackExecutionSampler",
                        "JfrRecurringCallbackExecutionSampler.ExecutionSampleCallback",
                    ],
                    "core.jni" : [
                        "CallVariant", "JNIGlobalHandles", "JNIImageHeapHandles", "JNIJavaCallVariantWrapperHolder", "JNIJavaCallWrapperHolder", "JNIJavaVMList",
                        "JNILibraryInitializer", "JNIMethodSupport", "JNIObjectHandles", "JNIOnLoadFunctionPointer", "JNIThreadLocalEnvironment",
                        "JNIThreadLocalPendingException", "JNIThreadLocalPrimitiveArrayViews", "JNIThreadLocalPrimitiveArrayViews.ReferencedArrayListNode",
                        "JNIThreadOwnedMonitors", "MissingJNIRegistrationUtils",
                    ],
                    "core.jni.access" : ["JNINativeLinkage", "JNIReflectionDictionary"],
                    "core.jni.functions" : [
                        "JNIFunctionTables", "JNIFunctions", "JNIFunctions.JNIEnvUnimplementedPrologue",
                        "JNIFunctions.JNIJavaVMUnimplementedPrologue",
                        "JNIFunctions.NewObjectWithObjectArrayArgFunctionPointer", "JNIFunctions.Support",
                        "JNIFunctions.Support.JNIDetachThreadOrDestroyVMPrologue",
                        "JNIFunctions.Support.JNIEnvEnterFatalOnFailurePrologue",
                        "JNIFunctions.Support.JNIEnvEnterPrologue",
                        "JNIFunctions.Support.JNIExceptionHandlerDetachAndReturnJniErr",
                        "JNIFunctions.Support.JNIExceptionHandlerReturnFalse",
                        "JNIFunctions.Support.JNIExceptionHandlerReturnJniErr",
                        "JNIFunctions.Support.JNIExceptionHandlerReturnMinusOne",
                        "JNIFunctions.Support.JNIExceptionHandlerReturnNullHandle",
                        "JNIFunctions.Support.JNIExceptionHandlerReturnNullWord",
                        "JNIFunctions.Support.JNIExceptionHandlerReturnZero",
                        "JNIFunctions.Support.JNIExceptionHandlerVoid",
                        "JNIFunctions.Support.JNIJavaVMEnterAttachThreadManualJavaThreadPrologue",
                        "JNIFunctions.Support.ReturnEDetached", "JNIFunctions.Support.ReturnMinusOne",
                        "JNIFunctions.Support.ReturnMinusOneLong", "JNIFunctions.Support.ReturnNullHandle",
                        "JNIFunctions.Target_java_nio_Buffer", "JNIFunctions.UnimplementedWithJNIEnvArgument",
                        "JNIFunctions.UnimplementedWithJavaVMArgument", "JNIInvocationInterface",
                        "JNIInvocationInterface.Exports", "JNIInvocationInterface.Exports.JNICreateJavaVMPrologue",
                        "JNIInvocationInterface.Support", "JNIInvocationInterface.Support.1",
                        "JNIInvocationInterface.Support.JNIGetEnvPrologue",
                    ],
                    "core.jvmstat" : [
                        "AbstractPerfDataEntry", "MutablePerfDataEntry", "PerfDataEntry", "PerfDataHolder",
                        "PerfLong", "PerfLongConstant", "PerfLongCounter", "PerfLongVariable", "PerfLongVariant",
                        "PerfString", "PerfStringConstant", "PerfStringVariable", "PerfUnit", "PerfVariability",
                    ],
                    "core.libjvm" : ["LibJVMSupport"],
                    "core.locks" : ["DumpVMMutexes"],
                    "core.log" : [
                        "AbstractLog", "CoreLogSupport", "Debug", "DebugLog", "FunctionPointerLogHandler",
                        "FunctionPointerLogHandler.FatalLog", "FunctionPointerLogHandler.LogFunctionPointer",
                        "FunctionPointerLogHandler.VoidFunctionPointer", "LogHandlerExtension", "LogOutputStream",
                        "Loggers", "NoopLog", "RealLog", "RealLog.BacktracePrinter", "StringBuilderLog",
                    ],
                    "core.memory" : ["UnmanagedMemorySupportImpl"],
                    "core.meta" : [
                        "SubstrateMethodOffsetConstant", "SubstrateMethodPointerConstant",
                        "CompressedNullConstant", "DirectSubstrateObjectConstant", "ObjectConstantEquality", "SubstrateMethodRefConstant",
                        "SubstrateMethodRefStamp", "SubstrateMethodRefStamp.Kind", "SubstrateObjectConstant", "SubstrateObjectConstantEquality",
                    ],
                    "core.metadata" : [
                        "MetadataTracer", "MetadataTracer.DisableTracing", "MetadataTracer.DisableTracingImpl",
                        "MetadataTracer.DisableTracingNoOp", "MetadataTracer.Options",
                        "MetadataTracer_Options_OptionDescriptors",
                    ],
                    "core.metaspace" : ["AbstractMetaspace", "AbstractMetaspace.DumpMetaspaceInfo", "AbstractMetaspace.MetaspaceTearDownHook"],
                    "core.methodhandles" : [
                        "BoundMethodHandleUtils", "LambdaFormCacheTransformer",
                        "MethodHandleCallerSensitiveSupport", "MethodHandleInterpreterUtils",
                        "MethodHandleIntrinsicImpl", "MethodHandleIntrinsicImpl.1",
                        "MethodHandleIntrinsicImpl.Variant", "MethodHandleLinkInfo", "MethodTypeInternTable",
                        "RuntimeCallSiteTargetSupport",
                        "RuntimeCallSiteTargetSupport.CallSiteDependencyState",
                        "RuntimeCallSiteTargetSupport.DependentInvalidation",
                        "RuntimeCallSiteTargetSupport.Registration", "RuntimeMethodHandleLinker",
                        "RuntimeMethodHandleLinker.LinkedInvoke",
                        "Target_java_lang_invoke_BootstrapMethodInvoker_VM_BSCI",
                        "Target_java_lang_invoke_BoundMethodHandle",
                        "Target_java_lang_invoke_BoundMethodHandle_Specializer",
                        "Target_java_lang_invoke_BoundMethodHandle_SpeciesData",
                        "Target_java_lang_invoke_BoundMethodHandle_Species_L", "Target_java_lang_invoke_CallSite",
                        "Target_java_lang_invoke_ClassSpecializer",
                        "Target_java_lang_invoke_ClassSpecializer_Factory",
                        "Target_java_lang_invoke_ClassSpecializer_SpeciesData",
                        "Target_java_lang_invoke_ConstantCallSite_NoRuntimeClassLoading",
                        "Target_java_lang_invoke_DelegatingMethodHandle",
                        "Target_java_lang_invoke_DirectMethodHandle",
                        "Target_java_lang_invoke_InvokerBytecodeGenerator", "Target_java_lang_invoke_Invokers",
                        "Target_java_lang_invoke_LambdaForm", "Target_java_lang_invoke_LambdaForm_NamedFunction",
                        "Target_java_lang_invoke_MethodHandle", "Target_java_lang_invoke_MethodHandleImpl",
                        "Target_java_lang_invoke_MethodHandleImpl_ArrayAccessor",
                        "Target_java_lang_invoke_MethodHandleImpl_IntrinsicMethodHandle",
                        "Target_java_lang_invoke_MethodHandleImpl_WrappedMember",
                        "Target_java_lang_invoke_MethodHandleNatives",
                        "Target_java_lang_invoke_MethodHandleNatives_Constants",
                        "Target_java_lang_invoke_MethodHandleStatics",
                        "Target_java_lang_invoke_MethodHandles_Lookup", "Target_java_lang_invoke_MethodType",
                        "Target_java_lang_invoke_MethodTypeForm",
                        "Target_java_lang_invoke_MutableCallSite_NoRuntimeClassLoading",
                        "Target_java_lang_invoke_SimpleMethodHandle", "Target_java_lang_invoke_VarForm",
                        "Target_java_lang_invoke_VarHandle", "Target_java_lang_invoke_VarHandle_AccessDescriptor",
                        "Target_java_lang_invoke_VarHandles",
                        "Target_java_lang_invoke_VolatileCallSite_NoRuntimeClassLoading",
                        "Util_java_lang_invoke_MethodHandle", "Util_java_lang_invoke_MethodHandleNatives",
                    ],
                    "core.monitor" : [
                        "MonitorFastPath", "MonitorInflationCause", "MonitorSnippets", "MonitorSupport",
                        "MultiThreadedMonitorSupport", "Target_jdk_internal_misc_Blocker",
                    ],
                    "core.nodes" : [
                        "SubstrateIndirectCallTargetNode",
                        "CFunctionCaptureNode", "CFunctionEpilogueMarker", "CFunctionEpilogueNode", "CFunctionPrologueDataNode", "CFunctionPrologueMarker",
                        "CFunctionPrologueNode", "CPrologueData", "ClusterNode", "CodeSynchronizationNode", "SafepointCheckNode",
                        "SafepointCheckNode.SafepointPendingConditionalNode", "SubstrateMethodCallTargetNode",
                    ],
                    "core.nodes.foreign" : [
                        "MemoryArenaValidInScopeNode", "ScopedMemExceptionHandlerClusterNode", "ScopedMemExceptionHandlerClusterNode.ClusterBeginNode",
                        "ScopedMemExceptionHandlerClusterNode.ExceptionInputNode", "ScopedMemExceptionHandlerClusterNode.ExceptionPathNode",
                        "ScopedMemExceptionHandlerClusterNode.RegularPathNode", "ScopedMethodNode", "ScopedMethodNode.Type",
                    ],
                    "core.option" : [
                        "CommonOptions", "CommonOptions.InitializationValueBuildTime", "CommonOptions.InitializationValueRunTime",
                        "CommonOptions.InitializationValueTransformer", "CommonOptions_OptionDescriptors", "CommonOptions_OptionDescriptors.1",
                        "GCOptionValue",
                    ],
                    "core.os" : [
                        "AbstractCommittedMemoryProvider", "AbstractCopyingImageHeapProvider",
                        "AbstractImageHeapProvider", "AbstractRawFileOperationSupport",
                        "AbstractRawFileOperationSupport.RawFileOperationSupportHolder", "AuxiliaryImageIOProvider",
                        "AuxiliaryImageIOProvider.FileDesc", "AuxiliaryImageProvider",
                        "BufferedFileOperationSupport", "BufferedFileOperationSupport.BufferedFile",
                        "BufferedFileOperationSupport.BufferedFileOperationSupportHolder", "CommittedMemoryProvider",
                        "CopyingImageHeapProvider", "ImageHeapProvider", "MemoryProtectionProvider",
                        "RawFileOperationSupport", "RawFileOperationSupport.FileAccessMode",
                        "RawFileOperationSupport.FileCreationMode", "RawFileOperationSupport.RawFileDescriptor",
                        "RawFileOperationSupport.RawFilePath", "VirtualMemoryProvider", "VirtualMemoryProvider.Access",
                    ],
                    "core.pltgot" : [
                        "GOTAccess", "GOTHeapSupport",
                        "GOTCall", "PLTGOTConfiguration",
                    ],
                    "core.posix" : [
                        "AbstractPosixSignalHandlerSupport", "IgnoreSignalsStartupHook",
                        "PosixAuxiliaryImageIOProvider", "PosixLogHandler",
                        "PosixNativeLibrarySupport", "PosixNativeLibrarySupport.PosixNativeLibrary",
                        "PosixProcessPropertiesSupport", "PosixRawFileOperationSupport",
                        "PosixRawFileOperationSupport.1", "PosixSidecarDataProvider", "PosixSignalHandlerSupport",
                        "PosixSignalHandlerSupport.DispatcherThread", "PosixSubstrateSegfaultHandler",
                        "PosixSystemPropertiesSupport", "PosixVirtualMemoryProvider",
                        "Target_java_io_UnixFileSystem_JNI", "UContextRegisterDumper",
                    ],
                    "core.posix.aarch64" : [
                        "AArch64DarwinUContextRegisterDumper", "AArch64LinuxUContextRegisterDumper",
                    ],
                    "core.posix.amd64" : ["AMD64DarwinUContextRegisterDumper", "AMD64LinuxUContextRegisterDumper"],
                    "core.posix.cosmo" : [
                        "AMD64CosmoUContextRegisterDumper", "CosmoLibCHelper", "CosmoLibCSupplier",
                        "CosmoLockingSupport", "CosmoNativeLibrarySupport",
                        "CosmoNativeLibrarySupport.CosmoNativeLibrary", "CosmoParker", "CosmoParkerFactory",
                        "CosmoPlatformThreads", "CosmoPlatformTimeUtils", "CosmoProcessPropertiesSupport",
                        "CosmoSignalHandlerSupport", "CosmoSignalHandlerSupport.DispatcherThread",
                        "CosmoSimpleImageHeapProvider", "CosmoStackOverflowSupport",
                        "CosmoSubstrateSegfaultHandler", "CosmoSystemPropertiesSupport",
                        "CosmoThreadCpuTimeSupport", "CosmoUtils", "CosmoVMThreads",
                        "CosmoVMThreads.PosixThreadLookup", "IgnoreSignalsStartupHook", "NotCosmoLibCSupplier",
                        "PthreadConditionUtils", "Target_java_io_UnixFileSystem_JNI",
                        "Target_java_lang_System_Cosmo", "Target_java_lang_Thread",
                        "Target_jdk_internal_misc_Signal", "UContextRegisterDumper",
                    ],
                    "core.posix.cosmo.headers" : [
                        "CSunMiscSignal", "CosmoDirectives", "CosmoLoader", "CosmoLoader.MynaSymbols",
                        "CosmoLoaderDirectives", "CosmoLoaderDirectives.Header", "Dlfcn", "Pthread",
                        "Pthread.NoTransition", "Pthread.pthread_attr_t", "Pthread.pthread_cond_t",
                        "Pthread.pthread_condattr_t", "Pthread.pthread_key_t", "Pthread.pthread_key_tPointer",
                        "Pthread.pthread_mutex_t", "Pthread.pthread_mutexattr_t", "Pthread.pthread_t",
                        "Pthread.pthread_tPointer", "Signal", "Signal.AdvancedSignalDispatcher",
                        "Signal.GregsPointer", "Signal.NoTransitions", "Signal.SignalDispatcher",
                        "Signal.SignalEnum", "Signal.VoidFunctionPointer", "Signal.mcontext_linux_aarch64_t",
                        "Signal.mcontext_linux_x86_64_t", "Signal.sigaction", "Signal.siginfo_t",
                        "Signal.sigset_tPointer", "Signal.ucontext_t", "Time", "Time.NoTransitions",
                        "Time.TimerTypeEnum", "Time.itimerval", "Time.timer_t", "Time.timespec", "Time.timeval",
                        "Time.timezone", "Time.tm",
                    ],
                    "core.posix.darwin" : [
                        "DarwinImageHeapProvider", "DarwinPhysicalMemorySupportImpl", "DarwinProcessPropertiesSupport",
                        "DarwinSystemPropertiesSupport",
                    ],
                    "core.posix.jdk" : ["Target_jdk_internal_misc_Signal"],
                    "core.posix.linux" : [
                        "DumpLinuxOSInfo", "LinuxImageHeapProvider", "LinuxOutlinedDataProvider",
                        "LinuxPhysicalMemorySupportImpl", "LinuxProcessPropertiesSupport",
                        "LinuxSystemPropertiesSupport",
                    ],
                    "core.posix.linux.shenandoah" : ["ShenandoahPhysicalMemorySupport"],
                    "core.posix.riscv64" : ["RISCV64LinuxUContextRegisterDumper"],
                    "core.posix.thread" : [
                        "PosixParker", "PosixParkerFactory", "PosixPlatformThreads", "PosixVMThreads",
                        "PosixVMThreads.PosixThreadLookup", "Target_java_lang_Thread",
                    ],
                    "core.reflect" : [
                        "AbstractCremaAccessor", "AbstractCremaConstructorAccessor", "CremaConstructorAccessor",
                        "CremaMethodAccessor", "CremaSerializationConstructorAccessor",
                        "FallbackCallerSensitiveCremaMethodAccessor",
                        "MissingReflectionRegistrationUtils", "RuntimeConstantPoolImpl", "RuntimeMetadataDecoderSupport", "UnsafeFieldUtil",
                    ],
                    "core.reflect.proxy" : ["DynamicProxySupport", "DynamicProxySupport.ProxyCacheKey"],
                    "core.reflect.serialize" : [
                        "MissingSerializationRegistrationError", "MissingSerializationRegistrationUtils",
                        "SerializationSupport",
                    ],
                    "core.reflect.target" : [
                        "AnnotationParserHelper", "Target_jdk_internal_misc_Unsafe_Reflection",
                        "Target_jdk_internal_reflect_MethodHandleFieldAccessorImpl",
                        "Target_sun_reflect_annotation_AnnotationInvocationHandler",
                        "Target_sun_reflect_annotation_AnnotationParser",
                        "Target_sun_reflect_annotation_AnnotationTypeMismatchExceptionProxy",
                        "Util_sun_reflect_annotation_AnnotationInvocationHandler",
                    ],
                    "core.riscv64" : ["RISCV64CPUFeatureAccess", "RISCV64FrameAccess"],
                    "core.sboutlining.concat" : [
                        "SubstrateSBConcatHelper", "SubstrateSBConcatHelper.CapacityCalculator",
                        "SubstrateSBConcatHelper.LengthCoderAndCapacityStruct",
                        "SubstrateSBConcatHelper.Target_java_lang_AbstractStringBuilder", "SubstrateStringConcatHelper",
                        "SubstrateStringConcatHelper.StringUtil",
                        "SubstrateStringConcatHelper.Target_java_lang_StringLatin1",
                        "SubstrateStringConcatHelper.Target_java_lang_StringUTF16",
                    ],
                    "core.snippets" : [
                        "ExceptionUnwind", "SnippetRuntime", "SnippetRuntime.SubstrateForeignCallDescriptor",
                        "SubstrateIsArraySnippets",
                    ],
                    "core.stack" : [
                        "JavaFrame", "JavaFrameAnchors", "JavaFrames", "JavaStackFrameVisitor", "JavaStackWalk",
                        "JavaStackWalkImpl", "JavaStackWalker", "ParameterizedStackFrameVisitor", "PhysicalStackFrameVisitor", "StackFrameVisitor",
                        "SubstrateInspectedFrame", "SubstrateInspectedFrame.LiveFrameLookupVisitor",
                        "SubstrateStackIntrospection", "SubstrateStackIntrospection.GuestAndHostVisitor",
                        "ThreadStackPrinter", "ThreadStackPrinter.StackFramePrintVisitor",
                    ],
                    "core.stringformat" : [
                        "StringFormat", "StringFormat.FormatContext", "StringFormat.FormatModifiers",
                        "StringFormatSpecifier",
                    ],
                    "core.thread" : [
                        "SafepointSlowpath.ForeignCalls",
                        "ComputeContinuationsSupported", "ContinuationInternals", "ContinuationShadowStack",
                        "ContinuationShadowStack.Allocators", "ContinuationShadowStack.Options",
                        "ContinuationShadowStackAllocator", "ContinuationShadowStackAllocator.Backend",
                        "ContinuationShadowStackAllocator.Budget", "ContinuationShadowStackAllocator.Chunk",
                        "ContinuationShadowStackAllocator.Slot",
                        "ContinuationShadowStack_Options_OptionDescriptors",
                        "ContinuationShadowStack_Options_OptionDescriptors.1", "ContinuationSupport",
                        "IsolateThreadCache", "IsolateThreadCache.State", "JavaLangThreadGroupSubstitutions",
                        "JavaSpinLockUtils", "JavaThreads", "JavaThreads.JavaThreadNumberSingleton",
                        "JavaThreads.VirtualThreadPinning", "JavaVMOperation", "NativeSpinLockUtils",
                        "NativeVMOperation", "NativeVMOperationData", "Parker", "Parker.ParkerFactory",
                        "PlatformThreads", "PlatformThreads.GetAllStackTracesOperation",
                        "PlatformThreads.GetAllThreadsOperation", "PlatformThreads.ThreadLocalKey",
                        "PlatformThreads.ThreadStartRoutinePrologue", "RecurringCallbackSupport",
                        "RecurringCallbackSupport.ConcealedOptions",
                        "RecurringCallbackSupport.RecurringCallbackTimer",
                        "RecurringCallbackSupport.RecurringCallbackTimer.RecurringCallbackAccessImpl",
                        "RecurringCallbackSupport.SafepointException", "Safepoint", "Safepoint.Options",
                        "SafepointCheckCounter", "SafepointSlowpath", "Safepoint_Options_OptionDescriptors",
                        "Target_java_lang_BaseVirtualThread", "Target_java_lang_ScopedValue",
                        "Target_java_lang_ScopedValue_Cache", "Target_java_lang_ScopedValue_CallableOp",
                        "Target_java_lang_ScopedValue_Carrier", "Target_java_lang_ScopedValue_Snapshot",
                        "Target_java_lang_Thread",
                        "Target_java_lang_ThreadGroup", "Target_java_lang_ThreadLocal",
                        "Target_java_lang_ThreadLocal_ThreadLocalMap", "Target_java_lang_Thread_Constants",
                        "Target_java_lang_Thread_FieldHolder", "Target_java_lang_Thread_ThreadIdentifiers",
                        "Target_java_lang_VirtualThread", "Target_java_lang_VirtualThread.AlwaysFalseAccessor",
                        "Target_java_lang_VirtualThread.DefaultSchedulerAccessor",
                        "Target_java_lang_VirtualThread.NondefaultSchedulerSupplier",
                        "Target_java_lang_VirtualThread.SchedulerAccessor",
                        "Target_java_util_concurrent_ForkJoinWorkerThread",
                        "Target_java_util_concurrent_ThreadPoolExecutor_Worker",
                        "Target_jdk_internal_misc_Unsafe_JavaThreads", "Target_jdk_internal_vm_Continuation",
                        "Target_jdk_internal_vm_ContinuationScope", "Target_jdk_internal_vm_ContinuationSupport",
                        "Target_jdk_internal_vm_ScopedValueContainer", "Target_jdk_internal_vm_StackChunk",
                        "Target_jdk_internal_vm_ThreadContainer",
                        "Target_jdk_internal_vm_ThreadContainers", "Target_sun_nio_ch_Interruptible", "ThreadData",
                        "ThreadGroupIdAccessor", "ThreadListenerSupport", "ThreadLocalHandshake",
                        "ThreadStatusTransition", "ThreadSuspendSupport", "ThreadsLock",
                        "ThreadsLock.ThreadsLockAccess", "UnacquiredThreadData", "VMOperation",
                        "VMOperation.SystemEffect", "VMOperationControl", "VMOperationControl.AllocationFreeQueue",
                        "VMOperationControl.JavaVMOperationQueue", "VMOperationControl.NativeStopVMOperationThread",
                        "VMOperationControl.NativeVMOperationQueue", "VMOperationControl.OpInProgress",
                        "VMOperationControl.VMOpHistory", "VMOperationControl.VMOpStatus",
                        "VMOperationControl.VMOpStatusChange", "VMOperationControl.VMOperationThread",
                        "VMOperationControl.WorkQueues", "VMOperationListener", "VMOperationListenerSupport",
                        "VMThreads", "VMThreads.1", "VMThreads.ActionOnTransitionToJavaSupport",
                        "VMThreads.SafepointBehavior", "VMThreads.StatusSupport", "VMThreads.ThreadLookup",
                        "VirtualThreadHelper", "VirtualThreadMountListener", "VirtualThreadMountListener.Listeners",
                    ],
                    "core.threadlocal" : ["VMThreadLocalInfo", "VMThreadLocalInfos", "VMThreadLocalOffsetProvider", "VMThreadLocalSupport"],
                    "core.util" : [
                        "ArchiveSupport", "ByteArrayReader", "ByteFormattingUtil", "ByteFormattingUtil.Unit", "ClasspathUtils",
                        "EnvVariableUtils", "EnvVariableUtils.EnvironmentVariable", "ExitStatus", "MetricsLogUtils", "MetricsLogUtils.MemoryUnit",
                        "MetricsLogUtils.MemoryUnit.1", "MetricsLogUtils.MemoryUnit.2", "MetricsLogUtils.MemoryUnit.3",
                        "MetricsLogUtils.MemoryUnit.4", "MetricsLogUtils.TimeUnit", "MetricsLogUtils.TimeUnit.1",
                        "MetricsLogUtils.TimeUnit.2", "MetricsLogUtils.TimeUnit.3", "NonmovableByteArrayReader", "NonmovableByteArrayTypeReader", "PointerUtils", "Timer",
                        "UserError", "UserError.UserException",
                    ],
                    "core.util.coder" : ["ByteStream", "ByteStreamAccess", "NativeCoder", "Pack200Coder"],
                    "core.windows" : [
                        "WindowsImageHeapProvider", "WindowsLogHandler", "WindowsParker", "WindowsParkerFactory",
                        "WindowsPlatformThreads", "WindowsProcessPropertiesSupport", "WindowsRegisterDumper",
                        "WindowsSignalHandlerSupport", "WindowsSubstrateSegfaultHandler",
                        "WindowsSystemPropertiesSupport", "WindowsVMThreads", "WindowsVirtualMemoryProvider",
                    ],
                    "graal" : [
                        "GraalCompilerSupport", "GraalSupport", "GraalSupport.GraalTeardownHook", "RuntimeCPUFeatureRegion", "RuntimeCompilationSupport", "RuntimeCompilationSupport.1",
                        "RuntimeCompilationSupport.GraphChunk", "RuntimeCompilationSupport.HeapBlobProfileSource", "SubstrateGraalUtils", "SubstrateGraalUtils.1", "SubstrateGraalUtils.2",
                        "SubstrateGraalUtils.Options", "SubstrateGraalUtils_Options_OptionDescriptors", "SubstrateGraalUtils_Options_OptionDescriptors.1",
                    ],
                    "graal.meta" : [
                        "EncodedLineNumberTable", "GuestRuntimeConfiguration", "GuestRuntimeGraphs", "GuestRuntimeSuites", "GuestSnippetPlugins", "RuntimeCodeInstaller",
                        "RuntimeCodeInstaller.ObjectConstantsHolder", "RuntimeCodeInstaller.RuntimeFrameInfoCustomization", "SubstrateCodeCacheProvider",
                        "SubstrateConstantFieldProvider", "SubstrateConstantReflectionProvider", "SubstrateField", "SubstrateInstalledCodeImpl",
                        "SubstrateMemoryAccessProviderImpl", "SubstrateMemoryAccessProviderImpl.1", "SubstrateMetaAccess", "SubstrateMethod",
                        "SubstrateSignature", "SubstrateType",
                    ],
                    "graal.meta.aarch64" : ["AArch64RuntimeCodeInstallerPlatformHelper"],
                    "graal.meta.amd64" : ["AMD64RuntimeCodeInstallerPlatformHelper"],
                    "graal.stubs" : ["SubstrateArrayCopyLookup", "SVMIntrinsicStubsGen"],
                    "graal.substitutions" : [
                        "GraalSubstitutions",
                        "GraalSubstitutions.IsEnabled",
                        "GraalSubstitutions.RuntimeCompilationEnabled",
                        "Target_com_sun_management_HotSpotDiagnosticMXBean",
                        "Target_jdk_graal_compiler_core_match_MatchRuleRegistry",
                        "Target_jdk_graal_compiler_debug_DebugContext_Immutable",
                        "Target_jdk_graal_compiler_debug_DebugContext_Immutable.ClearImmutableCache",
                        "Target_jdk_graal_compiler_debug_DebugContext_Invariants",
                        "Target_jdk_graal_compiler_debug_DebugDumpHandlersFactory",
                        "Target_jdk_graal_compiler_debug_DebugDumpHandlersFactory.CachedFactories",
                        "Target_jdk_graal_compiler_debug_IgvDumpChannel",
                        "Target_jdk_graal_compiler_debug_KeyRegistry",
                        "Target_jdk_graal_compiler_debug_TTY",
                        "Target_jdk_graal_compiler_debug_TimeSource",
                        "Target_jdk_graal_compiler_graphio_GraphProtocol",
                        "Target_jdk_graal_compiler_lir_phases_LIRPhase",
                        "Target_jdk_graal_compiler_management_JMXServiceProvider",
                        "Target_jdk_graal_compiler_nodes_NamedLocationIdentity_DB",
                        "Target_jdk_graal_compiler_nodes_graphbuilderconf_InvocationPlugins",
                        "Target_jdk_graal_compiler_nodes_graphbuilderconf_InvocationPlugins.PluginTransformer",
                        "Target_jdk_graal_compiler_phases_BasePhase",
                        "Target_jdk_graal_compiler_phases_common_inlining_walker_ComputeInliningRelevance",
                        "Target_jdk_graal_compiler_replacements_nodes_AMD64MathIntrinsicBinaryOp",
                        "Target_jdk_graal_compiler_replacements_nodes_AMD64MathIntrinsicUnaryOp",
                        "Target_jdk_graal_compiler_replacements_nodes_BinaryMathIntrinsicGenerationNode",
                        "Target_jdk_graal_compiler_replacements_nodes_UnaryMathIntrinsicGenerationNode",
                        "Target_jdk_graal_compiler_serviceprovider_GlobalAtomicLong",
                        "Target_jdk_graal_compiler_serviceprovider_GraalServices",
                        "Target_jdk_graal_compiler_serviceprovider_IsolateUtil",
                        "Target_jdk_vm_ci_code_TargetDescription",
                        "Target_jdk_vm_ci_code_TargetDescription.InlineObjectsAccessor",
                    ],
                    "interpreter" : [
                        "CachedInterpreterOperandStack", "CallSiteLink", "ConstantBytecodes", "CremaLinkResolver",
                        "CremaLoadingConstraints", "CremaRuntimeAccess", "CremaRuntimeAccess.1", "CremaRuntimeAccess.2",
                        "CremaRuntimeAccess.CremaKnownTypes", "CremaSupportImpl", "CremaSupportImpl.1",
                        "CremaSupportImpl.AbstractCremaDispatchTable", "CremaSupportImpl.AbstractCremaDispatchTable.FailingMethodKey",
                        "CremaSupportImpl.CanonicalMetaspaceLongArrayCache", "CremaSupportImpl.CanonicalMetaspaceLongArrayCache.Entry",
                        "CremaSupportImpl.CremaInstanceDispatchTable", "CremaSupportImpl.CremaInterfaceDispatchTable",
                        "CremaSupportImpl.CremaPartialMethod", "CremaSupportImpl.CremaPartialType",
                        "CremaVerifier", "CremaVerifier.1", "FailedCallSiteLink",
                        "HeapInterpreterFrame", "HeapInterpreterFrame.Access", "Interpreter", "Interpreter.1",
                        "Interpreter.IntrinsicRoot", "Interpreter.JNIDowncallRoot", "Interpreter.Root",
                        "Interpreter.OSRException", "Interpreter.OSRResult", "Interpreter.OSRReturn",
                        "Interpreter.StaticStorage", "InterpreterDirectives", "InterpreterDirectivesSupport",
                        "InterpreterDirectivesSupportImpl", "InterpreterDirectivesSupportImpl.InterpreterOpToken",
                        "InterpreterForeignFunctionsSupportImpl",
                        "InterpreterFrame", "InterpreterFrame.1", "InterpreterFrame.DebugState",
                        "InterpreterFrameAccess", "InterpreterKnownCompiledEntryPoints", "InterpreterOperandStack",
                        "InterpreterKnownCompiledEntryPoints.1", "InterpreterOperandStack.1",
                        "InterpreterOptions", "InterpreterOptions.1", "InterpreterOptions.Holder",
                        "InterpreterOptions_OptionDescriptors", "InterpreterOptions_OptionDescriptors.1",
                        "InterpreterStubSection", "InterpreterStubSection.1",
                        "InterpreterStubSection.FFMUpcallEnterPrologue", "InterpreterStubSection.ObjectArgumentKind",
                        "InterpreterStubSection.ObjectReturnKind", "InterpreterStubTable", "InterpreterSupportImpl",
                        "InterpreterStubSection.ThreadLocalInterpreterHandle", "InterpreterSupportImpl.1",
                        "InterpreterToVM", "InterpreterToVM.1", "InterpreterUtil", "MethodHandleLinkage",
                        "ResolvedInvokeDynamicConstant", "ReturnAddress", "RistrettoInterpreterSupport", "RuntimeInterpreterConstantPool",
                        "RuntimeInterpreterConstantPool.1", "SemanticJavaException", "SuccessfulCallSiteLink",
                        "ThreadListenerThreadLocalHandlesAllocator",
                    ],
                    "interpreter.debug" : [
                        "Bits", "DebuggerEvents", "DebuggerEventsImpl", "DummyDebuggerEventsImpl",
                        "EventHandler", "EventKind", "Location", "Location.1", "SteppingControl",
                    ],
                    "interpreter.fieldlayout" : [
                        "FieldLayout", "GreedyFieldLayoutStrategy", "GreedyFieldLayoutStrategy.1",
                        "GreedyFieldLayoutStrategy.FieldLayoutImpl",
                        "GreedyFieldLayoutStrategy.FieldLayoutImpl.ForInstanceFields",
                        "GreedyFieldLayoutStrategy.FieldLayoutImpl.ForStaticPrimitiveFields",
                        "GreedyFieldLayoutStrategy.FieldLayoutImpl.ForStaticReferenceFields",
                    ],
                    "interpreter.metadata" : [
                        "AccessChecks", "ByteUtils", "BytecodeStream", "Bytecodes", "Bytecodes.Flags",
                        "CremaFieldAccess", "CremaMethodAccess", "CremaMethodAccess.1", "CremaResolvedJavaFieldImpl",
                        "CremaResolvedJavaMethodImpl", "CremaResolvedJavaMethodImpl.CremaResolvedNativeJavaMethod",
                        "CremaResolvedMember", "CremaResolvedObjectType", "CremaResolvedObjectType.CremaRecordComponent",
                        "CremaResolvedObjectType.EnclosingMethodInfo", "FilteredAttributedElement",
                        "CremaTypeAccess", "InterpreterAnnotated", "InterpreterConstantPool",
                        "InterpreterConstantPool.1", "InterpreterConstantPool.LinkedInvoke",
                        "InterpreterConstantPool.LinkedInvokeCacheEntry", "InterpreterConstantPool.StickyConstantError",
                        "InterpreterConstantPoolPrimitiveEntry", "InterpreterResolvedInvokeGenericJavaMethod",
                        "InterpreterResolvedJavaField", "InterpreterResolvedJavaMethod",
                        "InterpreterResolvedJavaMethod.InlinedBy", "InterpreterResolvedJavaMethod.MethodData",
                        "InterpreterResolvedJavaMethod.PatchedSlotReset", "InterpreterResolvedJavaType",
                        "InterpreterResolvedObjectType", "InterpreterResolvedObjectType.VTableHolder",
                        "InterpreterResolvedPrimitiveType", "InterpreterResolvedPrimitiveType.1", "InterpreterUniverse",
                        "InterpreterUniverseImpl", "InterpreterUnresolvedSignature",
                        "InterpreterUnresolvedSignature.Builder", "Lazy", "Lazy.LazySupplier", "MetadataUtil",
                        "ReferenceConstant", "RuntimeClassHierarchyState", "RuntimeLoadedClassHierarchy",
                        "LookupSwitch", "RuntimeClassHierarchyState.ConcreteMethodDependent", "TableSwitch",
                        "UnsupportedResolutionException", "WithModifiers",
                    ],
                    # The heap frame layout and installState descriptor reference this type even without JIT.
                    "interpreter.metadata.profile" : [
                        "InterpreterProfilingOptions", "InterpreterProfilingOptions_OptionDescriptors",
                        "InterpreterProfilingOptions_OptionDescriptors.1", "MethodProfile", "MethodProfile.AdditionalTypeProfileData", "MethodProfile.BackedgeTargetBuilder",
                        "MethodProfile.BytecodeProfileInfo", "MethodProfile.Constants", "MethodProfile.ProfileSiteIndex",
                        "MethodProfile.ProfileSiteIndexBuilder",
                    ],
                    "interpreter.ristretto" : [
                        "IsInRuntimeCompiledCodeNode", "RistrettoProfileReplay.ConstantCacheKey", "RistrettoProfileReplay.FieldCacheKey",
                        "RistrettoProfileReplay.InvokeCacheKey", "RistrettoProfileReplay.MethodLinkage", "RistrettoProfileReplay.PendingConstant",
                        "RistrettoProfileReplay.PendingDynamic", "RistrettoProfileReplay.ProfileViewKey", "RistrettoProfileReplay.TypeKey",
                        "RistrettoCallSiteTargetAssumptionStartupHook", "RistrettoConstants", "RistrettoDirectives", "RistrettoInterpreterSupportImpl",
                        "RistrettoOSRStartLowering", "RistrettoOSRStartLowering.EntryReads", "RistrettoOSRSupport",
                        "RistrettoOptions", "RistrettoOptions.ConcealedOptions", "RistrettoOptionsStartupHook",
                        "RistrettoOptions_OptionDescriptors", "RistrettoOptions_OptionDescriptors.1", "RistrettoProfileReplay", "RistrettoProfileReplay.1",
                        "RistrettoProfileReplay.Linkage", "RistrettoProfileReplay.PendingField", "RistrettoProfileReplay.PendingInvoke",
                        "RistrettoProfileReplaySupport", "RistrettoProfileReplaySupport.1", "RistrettoProfileReplaySupport.2",
                        "RistrettoProfileReplaySupport.CaptureProfileProvider", "RistrettoProfileReplaySupport.ConcatRecipe",
                        "RistrettoProfileReplaySupport.DynamicOrigin", "RistrettoProfileReplaySupport.OriginRole", "RistrettoSuitesAdapter", "RistrettoUtils",
                        "RistrettoUtils.1", "RistrettoUtils.PublicationResult", "RistrettoWarmProfile", "RistrettoWarmProfile.1", "RistrettoWarmStart",
                        "RistrettoWarmStart.Capture",
                    ],
                    "interpreter.ristretto.compile" : [
                        "InterpreterDeoptEntryPoints", "InterpreterDeoptEntryPoints.1", "OSRTransitionNode", "RistrettoDeoptimizationSupport",
                        "RistrettoDeoptimizationSupport.1", "RistrettoDeoptimizationSupport.CallSiteLayout", "RistrettoDeoptimizedInterpreterFrame",
                        "RistrettoDeoptimizedInterpreterFrame.1", "RistrettoGraphBuilderPhase", "RistrettoGraphBuilderPhase.1", "RistrettoGraphBuilderPlugins",
                        "RistrettoGraphBuilderPlugins.1", "RistrettoGraphBuilderPlugins.2", "RistrettoInstalledCode", "RistrettoInvocationPluginPolicy",
                        "RistrettoMethodHandleLinkagePhase", "RistrettoMethodHandleLinkagePhase.Fields", "RistrettoMethodHandleWithExceptionPlugin",
                        "RistrettoMethodHandleWithExceptionPlugin.1", "RistrettoNoDeoptPhase", "RistrettoOnStackReplacementPhase", "RistrettoParser",
                        "RistrettoSpeculationLog", "RistrettoSpeculationLog.CompilationSpeculationLog", "RistrettoVirtualInterpreterFrame",
                    ],
                    "interpreter.ristretto.verify" : [
                        "RistrettoGraphJVMCITypeVerifier", "RistrettoGraphJVMCITypeVerifier.PendingValue",
                    ],
                    "interpreter.ristretto.meta" : [
                        "RistrettoConstantReflectionProvider", "RistrettoConstantReflectionProvider.1",
                        "RistrettoConstantPool", "RistrettoField", "RistrettoMetaAccess", "RistrettoMethod", "RistrettoMethod.InvokeLayout",
                        "RistrettoMethod.InvokeLayoutTable", "RistrettoMethodHandleAccessProvider", "RistrettoMethodHandleAccessProvider.1",
                        "RistrettoOSRBackedgeState", "RistrettoOSRBackedgeTable", "RistrettoReplacements", "RistrettoReplacements.RistrettoResolvedKeyPlugins",
                        "RistrettoStampProvider", "RistrettoStampUtils", "RistrettoType", "RistrettoUnresolvedSignature",
                    ],
                    "interpreter.ristretto.profile" : [
                        "RistrettoCompilationManager", "RistrettoCompilationManager.1",
                        "RistrettoCompilationManager.ProfileSupportTearDownHook",
                        "RistrettoCompilationManager.QueueCompilerThread", "RistrettoCompilationManager.RistrettoCompilerThread",
                        "RistrettoCompilationManager.StatisticsSnapshot", "RistrettoCompilationRequest",
                        "RistrettoCompileStateMachine", "RistrettoDiagnostics", "RistrettoProfileSupport", "RistrettoProfilingInfo",
                    ],
                },
                "SVM_CONFIGURE" : {
                    "configure" : [
                        "ClassNameSupport", "ConditionalConfigurationParser", "ConditionalElement", "ConfigurationBase",
                        "ConfigurationFile", "ConfigurationParser", "ConfigurationParser.ConfigurationMethodDescriptor",
                        "ConfigurationParserOption", "ConfigurationTypeDescriptor", "ConfigurationTypeDescriptor.Kind",
                        "LambdaConfigurationTypeDescriptor", "NamedConfigurationTypeDescriptor",
                        "ProxyConfigurationTypeDescriptor", "ResourceConfigurationParser", "ResourcesRegistry",
                        "UnresolvedAccessCondition",
                    ],
                    "configure.config" : [
                        "AccessConditionPrintable", "ConfigurationMemberInfo",
                        "ConfigurationMemberInfo.ConfigurationMemberAccessibility",
                        "ConfigurationMemberInfo.ConfigurationMemberDeclaration", "ConfigurationMethod",
                        "ConfigurationType", "FieldInfo", "ForeignConfigurationWriter", "ResourceConfiguration",
                        "ResourceConfiguration.BundleConfiguration", "ResourceConfiguration.ResourceEntry",
                        "SignatureUtil",
                    ],
                    "configure.config.conditional" : ["AccessConditionResolver"],
                },
                "SVM_FOREIGN" : {
                    "core.foreign.phases" : [
                        "SubstrateOptimizeSharedArenaAccessPhase", "SubstrateOptimizeSharedArenaAccessPhase.1", "SubstrateOptimizeSharedArenaAccessPhase.1.1",
                        "SubstrateOptimizeSharedArenaAccessPhase.2", "SubstrateOptimizeSharedArenaAccessPhase.DominatedCall",
                        "SubstrateOptimizeSharedArenaAccessPhase.MinimalSessionChecks", "SubstrateOptimizeSharedArenaAccessPhase.OptimizeSharedArenaConfig",
                        "SubstrateOptimizeSharedArenaAccessPhase.PhiKey", "SubstrateOptimizeSharedArenaAccessPhase.ReachingDefScope",
                        "SubstrateOptimizeSharedArenaAccessPhase.ScopedAccess", "SubstrateOptimizeSharedArenaAccessPhase.ScopedMemoryAccess",
                        "SubstrateOptimizeSharedArenaAccessPhase.ScopedSafepoint", "SubstrateOptimizeSharedArenaAccessPhase.SessionStateRawGraphCluster",
                    ],
                    "core.foreign" : [
                        "ABIs", "ABIs.ARM64", "ABIs.Downcalls", "ABIs.LinuxAArch64", "ABIs.MacOsAArch64",
                        "ABIs.SysV", "ABIs.Unsupported", "ABIs.Upcalls", "ABIs.Win64", "ABIs.X86_64", "AbiUtils",
                        "AbiUtils.1", "AbiUtils.Registers", "AbiUtils.TrampolineTemplate", "DirectUpcallBindings",
                        "ForeignAPIPredicates", "ForeignAPIPredicates.Enabled",
                        "ForeignAPIPredicates.SharedArenaConfiguration",
                        "ForeignAPIPredicates.SharedArenasDisabled", "ForeignAPIPredicates.SharedArenasEnabled",
                        "ForeignFunctionCalls", "ForeignFunctionsRuntime", "ForeignFunctionsRuntime.1",
                        "ForeignFunctionsRuntime.DirectUpcallKey", "ForeignFunctionsRuntime.DowncallHandleKey",
                        "ForeignFunctionsRuntime.InterpreterUpcallData", "ForeignFunctionsRuntime.LinkRequest",
                        "ForeignFunctionsRuntime.MissingForeignRegistrationUtils", "JavaEntryPointInfo",
                        "LinkedUpcallPool", "LinkedUpcallPool.Binding", "LookupNativeLibraries",
                        "NativeEntryPointInfo", "RuntimeSystemLookup", "StubInvokerPointer", "SubstrateForeignUtil",
                        "SubstrateMappedMemoryUtils", "SyncCloseScopeOperation",
                        "Target_java_lang_foreign_SymbolLookup", "Target_java_nio_MappedMemoryUtils",
                        "Target_jdk_internal_foreign_MemorySessionImpl", "Target_jdk_internal_foreign_SystemLookup",
                        "Target_jdk_internal_foreign_SystemLookup_WindowsFallbackSymbols",
                        "Target_jdk_internal_foreign_Utils_BaseAndScale",
                        "Target_jdk_internal_foreign_abi_AbstractLinker",
                        "Target_jdk_internal_foreign_abi_AbstractLinker_LinkRequest",
                        "Target_jdk_internal_foreign_abi_NativeEntryPoint",
                        "Target_jdk_internal_foreign_abi_SharedUtils",
                        "Target_jdk_internal_foreign_abi_SoftReferenceCache",
                        "Target_jdk_internal_foreign_abi_UpcallLinker",
                        "Target_jdk_internal_foreign_abi_UpcallLinker_CallRegs",
                        "Target_jdk_internal_foreign_abi_UpcallStubs",
                        "Target_jdk_internal_foreign_abi_UpcallStubs.1",
                        "Target_jdk_internal_foreign_abi_aarch64_linux_LinuxAArch64Linker",
                        "Target_jdk_internal_foreign_abi_aarch64_macos_MacOsAArch64Linker",
                        "Target_jdk_internal_foreign_abi_x64_sysv_SysVx64Linker",
                        "Target_jdk_internal_foreign_abi_x64_windows_Windowsx64Linker",
                        "Target_jdk_internal_misc_ScopedMemoryAccess",
                        "Target_jdk_internal_misc_ScopedMemoryAccess_ScopedAccessError", "TrampolineSet",
                        "TrampolineSet.InstructionCacheOperation", "TrampolineSet.TrampolineObjects",
                        "UpcallStubFactoryDecorator", "Util_java_lang_foreign_SymbolLookup",
                        "Util_java_lang_foreign_SymbolLookup.1", "Util_java_lang_foreign_SymbolLookup.2",
                        "Util_java_lang_foreign_SymbolLookup.3",
                    ],
                },
            },
        },

        "SVM_VMACCESS_SUPPORT" : {
            "native" : True,
            "description" : "Native Image support for isolated VMAccess",
            "layout" : {
                "builder/guest/svm-snippets.jar" : "dependency:SVM_GUEST_SNIPPETS",
            },
        },

        "SVM_GRAALVM_SUPPORT" : {
            "native" : True,
            "platformDependent" : True,
            "description" : "SubstrateVM support distribution for the GraalVM",
            "layout" : {
                "debug/": ["file:debug/gdbpy/gdb-debughelpers.py"],
                "clibraries/" : ["extracted-dependency:substratevm:SVM_HOSTED_NATIVE"],
                "builder/clibraries/" : ["extracted-dependency:substratevm:SVM_HOSTED_NATIVE"],
                "builder/lib/" : ["dependency:com.oracle.svm.native.reporterchelper", "dependency:ZSTD_JNI"],
                "schemas/reachability-metadata-schema.json" : ["file:schemas/reachability-metadata-schema-v1.2.0.json"],
                "skills/" : ["file:skills/*"],
                # Note: `ld64.lld` is a symlink to `lld`, but it is dereferenced here.
                "bin/" : ["extracted-dependency:LLVM_LLD_STANDALONE/bin/ld64.lld"],
            },
        },

        "SVM_NFI_NONE_JAR" : {
            "description" : "Almost empty jar for the none NFI backend",
            "subDir": "src",
            "dependencies": [
                "com.oracle.svm.truffle.nfi.none", # to avoid `MX_BUILD_EXPLODED=true mx build` failing
            ],
            "maven": False
        },

        "SVM_NFI_GRAALVM_SUPPORT" : {
            "native" : True,
            "platformDependent" : True,
            "description" : "Native libraries and headers for SubstrateVM NFI support",
            "layout" : {
                "native-image.properties": "file:mx.substratevm/language-nfi.properties",
                "builder/clibraries-libffi/" : [
                    "extracted-dependency:truffle:LIBFFI_DIST"
                ],
                "builder/clibraries-libffi/include/" : [
                    "file:src/com.oracle.svm.libffi/include/svm_libffi.h",
                    "extracted-dependency:truffle:TRUFFLE_NFI_GRAALVM_SUPPORT/include/trufflenfi.h",
                ],
                # The following files are intentionally left empty. The "none" backend is actually nothing, but we still
                # need some files so native-image doesn't complain about missing files on the classpath.
                "truffle-nfi-none.jar" : "dependency:SVM_NFI_NONE_JAR",
                "builder/svm-none.jar" : "dependency:SVM_NFI_NONE_JAR",
                "builder/clibraries-none/.empty.h" : "file:src/com.oracle.svm.libffi/include/empty.h",
            },
        },

        "SVM_TRUFFLE_RUNTIME_GRAALVM_SUPPORT" : {
            "native" : True,
            "platformDependent" : True,
            "description" : "Native libraries and headers for SubstrateVM NFI support",
            "layout" : {
                "builder/include/" : [
                    "file:src/com.oracle.svm.libffi/include/svm_libffi.h",
                    "extracted-dependency:truffle:TRUFFLE_NFI_GRAALVM_SUPPORT/include/trufflenfi.h",
                ],
                "builder/" : [
                    "extracted-dependency:truffle:LIBFFI_DIST"
                ],
            },
        },

        "NATIVE_IMAGE_LICENSE_GRAALVM_SUPPORT" : {
            "native" : True,
            "platformDependent" : False,
            "description" : "Native Image support distribution for the GraalVM",
            "layout" : {
                "LICENSE_NATIVEIMAGE.txt" : "file:LICENSE",
            },
        },

        "NATIVE_IMAGE_JUNIT_SUPPORT" : {
            "native" : True,
            "description" : "Native-image based junit testing support",
            "layout" : {
                "native-image.properties" : "file:mx.substratevm/macro-junit.properties",
                "svm-junit.packages" : "file:mx.substratevm/svm-junit.packages",
            },
        },

        "SVM_FOREIGN": {
            "subDir": "src",
            "description" : "SubstrateVM support for the Foreign API",
            "dependencies": [
                "com.oracle.svm.hosted.foreign",
            ],
            "distDependencies": [
                "compiler:GRAAL",
                "SVM"
            ],
            "moduleInfo" : {
                "name" : "org.graalvm.nativeimage.foreign",
                "opens" : [
                    "com.oracle.svm.core.foreign                  to org.graalvm.nativeimage.builder"
                ],
                "requires" : [
                    "org.graalvm.nativeimage.builder",
                    "org.graalvm.nativeimage.configure",
                    "org.graalvm.collections",
                ],
                "exports" : [
                    "* to org.graalvm.nativeimage.builder",
                    "com.oracle.svm.hosted.foreign to jdk.graal.compiler"
                ],
                "requiresConcealed": {
                    "jdk.internal.vm.ci" : [
                        "jdk.vm.ci.meta",
                        "jdk.vm.ci.meta.annotation",
                        "jdk.vm.ci.code",
                        "jdk.vm.ci.amd64",
                        "jdk.vm.ci.aarch64",
                    ],
                    "java.base": [
                        "jdk.internal.misc",
                        "jdk.internal.util",
                        "jdk.internal.foreign",
                        "jdk.internal.foreign.abi",
                        "jdk.internal.foreign.abi.x64",
                        "jdk.internal.foreign.abi.x64.sysv",
                        "jdk.internal.foreign.abi.x64.windows",
                        "jdk.internal.foreign.abi.aarch64",
                        "jdk.internal.foreign.abi.aarch64.macos",
                        "jdk.internal.foreign.abi.aarch64.linux",
                    ],
                },
            },
            "maven" : False,
        },

        "SVM_LLVM" : {
            "subDir" : "src",
            "description" : "LLVM backend for Native Image",
            "dependencies" : ["com.oracle.svm.core.graal.llvm"],
            "distDependencies" : [
                "SVM",
                "sdk:LLVM_TOOLCHAIN"
            ],
            "javaProperties": {
                "llvm.bin.dir": "<path:LLVM_TOOLCHAIN>/bin/",
            },
            "exclude": [
                "LLVM_WRAPPER_SHADOWED",
            ],
            "moduleInfo" : {
                "name" : "org.graalvm.nativeimage.llvm",
                "exports" : [
                    "* to org.graalvm.nativeimage.builder,org.graalvm.nativeimage.base,org.graalvm.nativeimage.bitcode",
                ],
                "requires" : [
                    "transitive org.graalvm.nativeimage.builder",
                    "transitive jdk.graal.compiler",
                    "transitive org.graalvm.collections",
                ],
            },
            "maven" : False,
        },

        "SVM_LLVM_GRAALVM_SUPPORT": {
            "native": True,
            "description": "LLVM backend support distribution for SVM",
            "layout": {
                "native-image.properties": "file:mx.substratevm/tool-llvm.properties",
            },
            "maven": False,
        },

        "SVM_BITCODE" : {
            "subDir" : "src",
            "description" : "Bitcode backend for Native Image: authors LLVM bitcode in-process through elide-toolchain's libLLVM-C",
            "dependencies" : ["com.oracle.svm.core.graal.bitcode"],
            "distDependencies" : [
                "SVM_LLVM",
            ],
            "exclude": [
                "LLVM_WRAPPER_SHADOWED",
            ],
            "moduleInfo" : {
                "name" : "org.graalvm.nativeimage.bitcode",
                "exports" : [
                    "* to org.graalvm.nativeimage.builder,org.graalvm.nativeimage.base",
                ],
                "requires" : [
                    "transitive org.graalvm.nativeimage.llvm",
                ],
            },
            "maven" : False,
        },

        "SVM_BITCODE_GRAALVM_SUPPORT": {
            "native": True,
            "description": "Bitcode backend support distribution for SVM",
            "layout": {
                "native-image.properties": "file:mx.substratevm/tool-bitcode.properties",
            },
            "maven": False,
        },

        "SVM_TRUFFLE_TCK" : {
            "subDir" : "src",
            "description" : "Truffle TCK",
            "dependencies" : ["com.oracle.svm.truffle.tck"],
            "distDependencies" : [
                "SVM",
                "sdk:NATIVEBRIDGE",
                "truffle:TRUFFLE_RUNTIME"
            ],
            "noMavenJavadoc": True,
            "maven": False,
        },

        "SVM_JDWP_SERVER": {
            "subDir": "src",
            "dependencies": [
                "com.oracle.svm.jdwp.server",
            ],
            "distDependencies": [
                "sdk:COLLECTIONS",
                "substratevm:SVM",
            ],
            "moduleInfo" : {
                "name" : "com.oracle.svm.jdwp.server",
            },
            "maven" : False,
        },

        "TRUFFLE_LANGUAGE_LIBRARY_COMMUNITY_GRAALVM_SUPPORT" : {
            "native" : True,
            "description" : "Community Truffle language library support distribution for the GraalVM",
            "layout" : {
                "native-image.properties" : "file:mx.substratevm/macro-truffle-language-library.properties",
            },
            "maven" : False,
        },

    },
}
