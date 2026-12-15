package main

import "testing"

func TestSplitCategoryName(t *testing.T) {
	tests := []struct {
		name            string
		raw             string
		wantPrefix      string
		wantDescription string
	}{
		{name: "provider convention", raw: " UK | GENERAL HD/4K ", wantPrefix: "UK", wantDescription: "GENERAL HD/4K"},
		{name: "description retains later pipes", raw: "AR| NEWS | INTERNATIONAL", wantPrefix: "AR", wantDescription: "NEWS | INTERNATIONAL"},
		{name: "plain category", raw: "Movies", wantDescription: "Movies"},
		{name: "empty prefix", raw: " | News", wantDescription: "| News"},
		{name: "empty description", raw: "UK | ", wantDescription: "UK |"},
		{name: "blank", raw: "  ", wantDescription: ""},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			prefix, description := splitCategoryName(test.raw)
			if prefix != test.wantPrefix || description != test.wantDescription {
				t.Fatalf("splitCategoryName(%q) = %q, %q; want %q, %q",
					test.raw, prefix, description, test.wantPrefix, test.wantDescription)
			}
		})
	}
}

func TestPopulateCategoryNameParts(t *testing.T) {
	category := Category{Name: "ASIA| HINDI"}
	populateCategoryNameParts(&category)
	if category.Name != "ASIA| HINDI" || category.Prefix != "ASIA" || category.Description != "HINDI" {
		t.Fatalf("category = %#v", category)
	}
	populateCategoryNameParts(nil)
}
