#!/usr/bin/env python3
"""Differential JNI smoke/fuzz validation; device parity remains authoritative.

Example:
  python3 scripts/validate-native-title-parser-host.py \
    --java-home /path/to/jdk --kotlin-home /path/to/kotlinc

Requires a Linux JDK, Kotlin compiler distribution, Python 3 and g++. Builds
only in a temporary directory. Runs the real JNI implementation with UBSan
and -Xcheck:jni against the unmodified production Kotlin parsing function.
The JVM and ART may implement Unicode regex differently: run Android parity
as well before adopting any native parser change.
"""

import argparse
import os
from pathlib import Path
import subprocess
import tempfile


HARNESS = r'''
package dev.mohamed.openiptv.domain

import java.lang.reflect.InvocationTargetException
import java.util.Locale
import kotlin.random.Random

fun main(args: Array<String>) {
    val titles = titleParityCorpus().toMutableList()
    titles += listOf(
        "HD|SD - Example", "VIP: HD|sd - Example", "HD - 𝟙. Title",
        "HD - 1𝟙. Title", "EN: 𝟚) Film", "HD - 🎬 Title", "HD - \uD800",
        "HD - \uDC00", "X".repeat(32768), "X".repeat(32769), "", "\u0000",
    )
    val random = Random(args[1].toInt())
    val prefixes = listOf("", "AR-SUBS - ", "VIP: ", "UK: ", "EN: ", "[[EN]] - ",
        "[AR]/[SUBS] - ", "A R - ", "NF: ", "_ - ", "--- - ", "AR--SUBS - ")
    val tokens = listOf("Title", "HD", "(US)", "(uk)", "(2024)", "(2200)", "(2201)",
        "(1870)", "(1869)", "HEVC", "RAW", "1.", "00001)", "NF", "●", "◉", "", "VIP:",
        " - ", "[AR]", "東京", "\u0000", "\uD800", "\uDC00", "UAE", "(AR)", "WEB-DL",
        "4K", "sd", "ḤD", "[", "]")
    val separators = listOf(" ", "  ", "\t", "\n", "", "|", " - ", "·", "_", "/")
    repeat(args[0].toInt()) {
        titles.add(buildString {
            append(prefixes.random(random))
            repeat(random.nextInt(1, 8)) {
                append(tokens.random(random))
                append(separators.random(random))
            }
        })
    }
    check(NativeTitleParser.isAvailable)
    check(NativeTitleParser.parseBatchRequired(emptyList()).isEmpty())
    var fallbacks = 0
    // Exercise the Kotlin chunker as well as the native 256-row boundary.
    for (chunk in titles.chunked(1025)) {
        val actual = NativeTitleParser.parseBatchWithStatsRequired(chunk)
        fallbacks += actual.kotlinFallbackCount
        for (i in chunk.indices) {
            val expected = parseProviderTitle(chunk[i])
            check(expected == actual.presentations[i]) {
                "Raw UTF-16: ${chunk[i].map { it.code.toString(16) }}\n" +
                    "Expected: $expected\nActual: ${actual.presentations[i]}"
            }
        }
    }
    // Bypass the Kotlin guard deliberately to verify hostile JNI boundary inputs.
    val method = NativeTitleParser::class.java.getDeclaredMethod(
        "nativeParseBatch", Array<String>::class.java, String::class.java,
    ).apply { isAccessible = true }
    val countries = (Locale.getISOCountries().toSet() + setOf("UK", "UAE", "QC"))
        .joinToString("|", "|", "|")
    for ((input, codes) in listOf(
        null to countries, arrayOfNulls<String>(1) to countries,
        Array(257) { "Title" } to countries, arrayOf("Title") to null,
    )) {
        try {
            method.invoke(NativeTitleParser, input, codes)
            error("Invalid JNI input was accepted")
        } catch (exception: InvocationTargetException) {
            check(exception.cause is IllegalArgumentException) { exception.toString() }
        }
    }
    println("PARITY PASSED: ${titles.size} rows, $fallbacks oracle fallbacks; JNI boundary checks passed")
}
'''


def run(command: list[str]) -> None:
    subprocess.run(command, check=True)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java-home", type=Path, default=os.environ.get("JAVA_HOME"))
    parser.add_argument("--kotlin-home", type=Path, default=os.environ.get("KOTLIN_HOME"))
    parser.add_argument("--iterations", type=int, default=120_000)
    parser.add_argument("--seed", type=int, default=93751)
    args = parser.parse_args()
    if args.java_home is None or args.kotlin_home is None:
        parser.error("provide --java-home and --kotlin-home (or JAVA_HOME and KOTLIN_HOME)")
    if args.iterations < 0:
        parser.error("--iterations must be non-negative")
    root = Path(__file__).resolve().parents[1]
    java = str(args.java_home / "bin/java")
    kotlin_lib = args.kotlin_home / "lib"
    stdlib = str(kotlin_lib / "kotlin-stdlib.jar")
    domain = root / "app/src/main/java/dev/mohamed/openiptv/domain"
    source = (domain / "MediaPresentation.kt").read_text()
    # Extract the oracle and its existing private helpers, without copying or
    # changing their implementation or pulling in unrelated Android UI classes.
    oracle = (
        source[:source.index("/**\n * Derives")]
        + source[source.index("internal fun parseProviderTitle("):
                 source.index("private fun MediaEntry.backendBurnedInSubtitleHint")]
        + source[source.index("private fun parseRecognizedPrefix"):]
    )
    probe = (root / "app/src/performanceProbe/java/dev/mohamed/openiptv/performance/NativeComparisonProbe.kt").read_text()
    corpus = probe[probe.index("private fun titleParityCorpus()"):]
    with tempfile.TemporaryDirectory(prefix="openiptv-native-parity-") as directory:
        work = Path(directory)
        (work / "NativeOracle.kt").write_text(oracle)
        (work / "NativeHarness.kt").write_text(HARNESS + "\n" + corpus)
        run([
            "g++", "-std=c++17", "-O2", "-Wall", "-Wextra", "-Werror", "-fvisibility=hidden",
            "-fPIC", "-shared", "-fsanitize=undefined", "-fno-sanitize-recover=all",
            "-I", str(args.java_home / "include"), "-I", str(args.java_home / "include/linux"),
            str(root / "app/src/main/cpp/native_title_parser.cpp"),
            "-o", str(work / "libopeniptv_titles.so"),
        ])
        run([
            java, "--enable-native-access=ALL-UNNAMED", "-cp", str(kotlin_lib / "*"),
            "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib", "-no-reflect",
            "-classpath", stdlib, "-d", str(work / "parity.jar"),
            str(work / "NativeOracle.kt"), str(work / "NativeHarness.kt"),
            str(domain / "NativeTitleParser.kt"),
        ])
        run([
            java, "--enable-native-access=ALL-UNNAMED", "-Xcheck:jni",
            f"-Djava.library.path={work}", "-cp", f"{work / 'parity.jar'}:{stdlib}",
            "dev.mohamed.openiptv.domain.NativeHarnessKt", str(args.iterations), str(args.seed),
        ])


if __name__ == "__main__":
    main()
