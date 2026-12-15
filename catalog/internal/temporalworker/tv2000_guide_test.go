package temporalworker

import (
	"fmt"
	"strings"
	"testing"
	"time"
)

func TestTV2000VerifiesThePublishedDayAndCrossesMidnight(t *testing.T) {
	loc, err := time.LoadLocation("Europe/Rome")
	if err != nil {
		t.Fatal(err)
	}
	day := time.Date(2026, 12, 8, 12, 0, 0, 0, loc)
	const page = `<title>Guida TV - Tv2000</title><a class="CalendarItem text-caption CalendarItem--active" href="/guida-tv/?date=20261208">Mar 08</a>
 <span class="ProgramList__item-text-start">23:43</span><span class="ProgramList__item-text-name"><a href="/film/">Saluti da Marte</a></span>
 <span class="ProgramList__item-text-start">01:00</span><span class="ProgramList__item-text-name">La Compieta</span>
 <span class="ProgramList__item-text-start">01:17</span><span class="ProgramList__item-text-name">Santo Rosario</span>`
	rows, err := parseTV2000Guide([]byte(page), day)
	if err != nil {
		t.Fatal(err)
	}
	if len(rows) != 3 || rows[0].ChannelName != "TV 2000" || rows[0].Title != "Saluti da Marte" || rows[0].Live ||
		!rows[0].StartAt.Equal(time.Date(2026, 12, 8, 22, 43, 0, 0, time.UTC)) || !rows[0].EndAt.Equal(time.Date(2026, 12, 9, 0, 0, 0, 0, time.UTC)) ||
		!rows[2].EndAt.IsZero() {
		t.Fatalf("unexpected TV2000 listings: %+v", rows)
	}
	for _, invalid := range []string{strings.Replace(page, "20261208", "20261207", 1), strings.Replace(page, "Guida TV - Tv2000", "Guida Radio", 1), strings.Replace(page, ">La Compieta<", "><", 1)} {
		if _, err := parseTV2000Guide([]byte(invalid), day); err == nil {
			t.Fatal("accepted incorrect or incomplete station schedule")
		}
	}
}

func TestTV2000AfterMidnightUsesThatDaysClockChange(t *testing.T) {
	loc, err := time.LoadLocation("Europe/Rome")
	if err != nil {
		t.Fatal(err)
	}
	page := func(date string, clocks ...string) []byte {
		body := "<title>Guida TV - Tv2000</title>" + fmt.Sprintf(`<a class="CalendarItem--active" href="/guida-tv/?date=%s">Date</a>`, date)
		for _, clock := range clocks {
			body += fmt.Sprintf(`<span class="ProgramList__item-text-start">%s</span><span class="ProgramList__item-text-name">Programme</span>`, clock)
		}
		return []byte(body)
	}
	fall := time.Date(2026, 10, 24, 12, 0, 0, 0, loc)
	rows, err := parseTV2000Guide(page("20261024", "23:00", "02:45", "02:15", "03:00"), fall)
	if err != nil {
		t.Fatal(err)
	}
	if d := rows[1].EndAt.Sub(rows[1].StartAt); d != 30*time.Minute {
		t.Fatalf("repeated hour duration = %v", d)
	}
	spring := time.Date(2026, 3, 28, 12, 0, 0, 0, loc)
	if _, err := parseTV2000Guide(page("20260328", "23:00", "02:20"), spring); err == nil {
		t.Fatal("accepted a nonexistent local time")
	}
}
