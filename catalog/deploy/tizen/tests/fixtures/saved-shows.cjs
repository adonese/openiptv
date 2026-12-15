// Saved shows for the signed-in browser fixture (opus-show-favorites). Installed before
// Home opens: account favorites saved on other devices, a show watched on another
// language copy, catalog episodes with air dates and one episode's account progress.
module.exports = function savedShowsFixture(f = window.fixture, rowsOnly = false) {
  const now = Date.now(), day = 86400000;
  const iso = offset => new Date(now + offset * day).toISOString();
  const date = offset => {
    const d = new Date(now + offset * day);
    return [d.getFullYear(), String(d.getMonth() + 1).padStart(2, "0"), String(d.getDate()).padStart(2, "0")].join("-");
  };
  const series = (id, name, extra = {}) => ({id: "1:series:" + id, remote_id: id, provider_id: 1, type: "SERIES", name,
    active: true, image_url: "", ...extra});
  const titled = (title, year) => ({presentation: {canonical_title: title, year}});
  const beaconEN = series("b-en", "EN - Beacon", titled("Beacon", 2020));
  f.accountFavorites = [
    {media_id: "1:series:q", event_at: iso(-1), media: series("q", "Quiet", {...titled("Quiet", 2019), added_at: iso(-40)})},
    {media_id: "1:series:s", event_at: iso(-3), media: series("s", "Harbor", {category_remote_id: "1"})},
    {media_id: "1:series:b-ar", event_at: iso(-5), media: series("b-ar", "AR - Beacon", titled("Beacon", 2020))},
    {media_id: "1:series:f", event_at: iso(-7), media: series("f", "Fresh", titled("Fresh", 2026))},
    {media_id: "1:series:old", event_at: iso(-10), media: series("old", "Old Show", {...titled("Old Show", 2001), added_at: iso(-20)})}
  ];
  // Beacon is watched on its English copy, two days ago, part-way through S1 E3.
  f.home.sections[1].items.push({kind: "EPISODE", id: "continue-b3", media_id: "1:episode:b-en3", provider_id: 1,
    continuation_type: "CONTINUE", parent_series: beaconEN,
    episode: {id: "1:episode:b-en3", series_id: beaconEN.id, series_remote_id: "b-en", provider_id: 1, name: "Three",
      season_number: 1, episode_number: 3, stream_url: "https://content.example/b3.mp4"},
    progress: {media_id: "1:episode:b-en3", media_type: "EPISODE", parent_series_id: beaconEN.id, season_number: 1,
      episode_number: 3, position_ms: 300000, duration_ms: 1800000, played_at: iso(-2)}});
  const episode = (series, n, aired) => ({id: "1:episode:" + series + n, series_id: "1:series:" + series, series_remote_id: series,
    provider_id: 1, season_number: 1, episode_number: n, name: "Episode " + n, air_date: date(aired),
    stream_url: "https://content.example/" + series + n + ".mp4"});
  const episodes = {"b-en": [episode("b-en", 1, -40), episode("b-en", 2, -30), episode("b-en", 3, -9), episode("b-en", 4, -1)],
    f: [episode("f", 1, -2)], q: [episode("q", 1, -60), episode("q", 2, -31)], s: [], "b-gr": [], other: []};
  f.savedReads = [];
  f.notices = [];
  f.directoryReply = (path) => {
    const url = new URL(path, "https://fixture.invalid"), route = decodeURIComponent(url.pathname), q = url.searchParams;
    if (route === "/v1/me/favorites") { f.savedReads.push(route); return {items: f.accountFavorites}; }
    if (route.endsWith("/episodes")) {
      const id = route.split("/")[3].slice("1:series:".length);
      f.savedReads.push("episodes/" + id);
      return {items: episodes[id] || []};
    }
    if (route.startsWith("/v1/me/progress/")) {
      f.savedReads.push("progress/" + route.split("/")[4]);
      const missing = new Error("Not found");
      missing.status = 404;
      throw missing;
    }
    if (route === "/v1/media" && q.get("type") === "SERIES" && q.get("q")) {
      return {items: [series("other", "Beacon Hill"), series("b-gr", "GR - Beacon", titled("Beacon", 2020))]};
    }
  };
  if (rowsOnly) return; // The offline name audit consumes these wire responses.
  // The account store, now reading this viewer's favorites from every device.
  f.library.destroy();
  f.activity.close();
  const activity = TVProfileActivity.create({session: f.session, storage: f.storage, scope: f.binding.scope,
    providerId: f.binding.providerId, identify: f.binding.identify, fetchFavorites: f.binding.favorites});
  const store = activity.wrapStore(f.store);
  const library = TVLibrary.create({root: document.querySelector("#library"), provider: f.provider, store, profileFeed: f.binding, activity,
    notice: text => f.notices.push(text), play: (item, options) => f.plays.push({item, options})});
  Object.assign(f, {library, activity, profileStore: store});
};
