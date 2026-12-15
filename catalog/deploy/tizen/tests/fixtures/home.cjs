function libraryTitles(count = 61) {
  const movies = Array.from({length: count}, (_, i) => ({
    kind: "movie", id: String(i), title: i === 0 ? "Café Soleil" : "Movie " + i, categoryId: i < 50 ? "1" : "2",
    duration: 5400000, rating: 1 + i % 10
  }));
  movies[1].title = "IR - All Is Lost (2013) دورافتاده - دوبله";
  movies[2].title = "Festival Cut - Lost (2004)";
  movies[3].title = "السُّودَان";
  const live = ["##### 4K #####", "*** Sports ***", "MAX 03 | No event", "Ended | fixture"].map((title, i) => ({
    kind: "live", id: "slot" + i, title, categoryId: "1"
  })).concat([{kind: "live", id: "1", title: "Café News", categoryId: "1", catchupDays: 2},
    {kind: "live", id: "2", title: "Evening Music", categoryId: "1"}]);
  return {movies, live};
}

function harborMovie() {
  return {stream_id: 40, name: "Harbor film", category_id: 1, container_extension: "wav"};
}
module.exports = {libraryTitles, harborMovie};
