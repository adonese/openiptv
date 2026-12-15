# Preserve the measurement harness and its observable output sinks. The production
# parser and presentation methods still receive the normal release R8 optimizations.
-keep class dev.mohamed.openiptv.performance.PerformanceProbeActivity** { *; }
-keep class dev.mohamed.openiptv.performance.NativeComparisonProbe** { *; }
