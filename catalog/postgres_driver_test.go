package main

import "testing"

func TestPostgresBindSkipsQuotedAndCommentedQuestionMarks(t *testing.T) {
	query := "SELECT ?, '?', \"?\", $$?$$, $body$?$body$, ? -- ?\n/* ? */ WHERE value=?"
	want := "SELECT $1, '?', \"?\", $$?$$, $body$?$body$, $2 -- ?\n/* ? */ WHERE value=$3"
	if got := postgresBind(query); got != want {
		t.Fatalf("postgresBind() = %q, want %q", got, want)
	}
}

func TestPostgresBindHandlesEscapedQuotes(t *testing.T) {
	query := "SELECT 'it''s ?', \"a" + "\"\"" + "?\", ?"
	want := "SELECT 'it''s ?', \"a" + "\"\"" + "?\", $1"
	if got := postgresBind(query); got != want {
		t.Fatalf("postgresBind() = %q, want %q", got, want)
	}
}
