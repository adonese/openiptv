"""Rebuild the parser fixtures from test cases, offline. No captured pages or listings."""
from datetime import date, timedelta
from pathlib import Path
import json

HERE = Path(__file__).resolve().parent


def write(name, value):
    if not isinstance(value, str):
        value = json.dumps(value, ensure_ascii=False, indent=2)
    (HERE / name).write_text(value + "\n", encoding="utf-8")


def aired(number):
    # Fixed boundary dates exercise both the HTML and JSON date parsers.
    if number == 1:
        return date(1999, 10, 20)
    offset = number - 44 if number < 54 else number - 54
    return (date(2000, 10, 11) if number < 54 else date(2001, 1, 17)) + timedelta(weeks=offset)


write("fribb-anime-list.json", [
    {"mal_id": 21, "type": "TV", "themoviedb_id": {"tv": 37854}},
    {"mal_id": 269, "type": "TV", "themoviedb_id": {"tv": 30984}, "season": {"tmdb": 1}},
    {"mal_id": 53998, "type": "TV", "themoviedb_id": {"tv": 30984}, "season": {"tmdb": 2},
     "episode_offset": {"tmdb": 13}},
    {"mal_id": 500, "type": "MOVIE", "themoviedb_id": {"movie": 456}},
    {"mal_id": 21, "type": "TV", "themoviedb_id": {"tv": 123}},
    {"mal_id": 0, "type": "TV", "themoviedb_id": {"tv": -1}},
])
names = {
    "pace": "One Pace (One Piece)",
    "one-piece": "One Piece",
    "attack-titan": "Attack on Titan",
    "hunter-x-hunter-1999": "Hunter × Hunter",
    "hunter-x-hunter": "Hunter x Hunter (2011)",
    "naruto-shippuden": "Naruto Shippuden",
    "bleach-thousand-year-blood-war": "Bleach (Bleach: Sennen Kessen-hen)",
    "detective-conan": "Detective Conan",
}
names.update({f"fixture-{i}": f"Example series {i}" for i in range(372 - len(names))})
write("afl-shows-index.html", '<div id="ShowList">\n' + "\n".join(
    f'<a href="/shows/{slug}">{name}</a>' for slug, name in names.items()
) + "\n</div>")

# Seven agreed filler episodes in the test season, plus disagreement cases.
shared = set(range(54, 61)) | {98, 99, 102}
mal_filler = shared | {50, 51}
def category(n):
    if n in shared:
        return "filler"
    if n in {10, 22, 25, 45, 61, 76, 80}:
        return "mixed_canon/filler"
    if n in {18, 50, 51}:
        return "anime_canon"
    return "manga_canon"


write("afl-one-piece.html", '<table class="EpisodeList">\n' + "\n".join(
    f'<tr class="{category(i)}"><td class="Number">{i}</td><td class="Date">{aired(i)}</td></tr>'
    for i in range(1, 111)
) + "\n</table>")
for first, last, suffix in [(1, 100, "p1"), (101, 120, "offset100")]:
    lines = ['<h1 class="title-name"><b>One Piece</b></h1>', '<p><span class="dark_text">Synonyms:</span> OP</p>', '<table>']
    for i in range(first, last + 1):
        badge = '<span class="icon-episode-type-bg">Filler</span>' if i in mal_filler else ""
        dt = aired(i)
        stamp = f'{"Jan Feb Mar Apr May Jun Jul Aug Sep Oct Nov Dec".split()[dt.month - 1]} {dt.day}, {dt.year}'
        lines.append(f'<tr class="episode-list-data"><td class="episode-number">{i}</td>'
                     f'<td>{badge}</td><td class="episode-aired">{stamp}</td></tr>')
    write(f"mal-one-piece-episode-{suffix}.html", "\n".join(lines) + "\n</table>")
write("jikan-anime-21.json", {"data": {"title": "One Piece", "title_synonyms": ["OP"]}})
for part, ids in [(1, range(44, 63)), (2, range(63, 71))]:
    write(f"jikan-21-episodes-p{part}.json", {
        "pagination": {"has_next_page": part == 1},
        "data": [{"mal_id": i, "aired": f"{aired(i)}T00:00:00Z", "filler": i in mal_filler, "recap": False} for i in ids],
    })
write("aniskip-21-300.json", {"found": True, "results": [
    {"skipType": "op", "episodeLength": 1400, "interval": {"startTime": 14.913, "endTime": 161.003}},
    {"skipType": "recap", "episodeLength": 1437.333, "interval": {"startTime": 180, "endTime": 220}},
]})
