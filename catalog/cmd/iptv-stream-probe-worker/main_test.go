package main

import "testing"

func TestProbeWorkerRunsOnlyOneActivityBatchAtATime(t *testing.T) {
	options := probeWorkerOptions()
	if options.MaxConcurrentActivityExecutionSize != 1 {
		t.Fatalf("MaxConcurrentActivityExecutionSize = %d, want 1", options.MaxConcurrentActivityExecutionSize)
	}
}
