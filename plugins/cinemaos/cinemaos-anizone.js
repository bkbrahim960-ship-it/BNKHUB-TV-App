/**
 * CinemaOS - AniZone (anizone.to) anime (Nuvio QuickJS plugin).
 * One HLS master per episode with several audio groups (Japanese + English, German on some titles) and soft subs,
 * so a single multi-audio link covers Sub and Dub (the player's audio track picker switches between them). Flow:
 *  id (kitsu:/anilist:/mal:/TMDB via arm.haglund.dev) -> AniList titles + year
 *  -> anizone.to/anime?search=<title> (items:JSON.parse('[...]') in the page; one entry per season/cour, so the
 *  entry is picked by exact title, then by start year) -> /anime/<slug>/<ep> -> vidstackPlayer(JSON.parse('{src,subtitles}')).
 * No auth, no Referer, no crypto. Host notes: no timers, no TextDecoder, 1 MB response cap.
 */
var ARM = 'https://arm.haglund.dev/api/v2';
var BASE = 'https://anizone.to';
var UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36';
var HEADERS = { 'User-Agent': UA, Accept: 'text/html,application/json,*/*' };

async function getJson(url, headers) {
  var res = await fetch(url, { headers: headers || { Accept: 'application/json' } });
  if (!res.ok) throw new Error('HTTP ' + res.status + ' ' + url);
  return await res.json();
}

/** -> [{ mal, anilist, kitsu, episode }] candidates, best first. */
async function resolveTargets(tmdbId, mediaType, season, episode) {
  var id = String(tmdbId || '').trim();
  var ep = Number(episode) || 1;
  var m = id.match(/^(kitsu|anilist|mal|myanimelist):(\d+)/i);
  if (m) {
    var src = m[1].toLowerCase() === 'mal' ? 'myanimelist' : m[1].toLowerCase();
    var r = {};
    try { r = (await getJson(ARM + '/ids?source=' + src + '&id=' + m[2])) || {}; } catch (e) {}
    var t = { mal: r.myanimelist, anilist: r.anilist, kitsu: r.kitsu, episode: ep };
    if (src === 'kitsu' && !t.kitsu) t.kitsu = Number(m[2]);
    if (src === 'anilist' && !t.anilist) t.anilist = Number(m[2]);
    if (src === 'myanimelist' && !t.mal) t.mal = Number(m[2]);
    return [t];
  }
  if (/^\d+$/.test(id)) {
    var list;
    try { list = await getJson(ARM + '/themoviedb?id=' + id); } catch (e) { return []; }
    if (!Array.isArray(list)) return [];
    var out = [];
    var s = Number(season) || 1;
    // ARM often files every cour of a show under TMDB season 1 (The Apothecary Diaries), so later
    // seasons matched nothing. With no entry for this season, the s-th TV entry (oldest first) stands for it.
    list = (function (l, n) {
      var tv = l.filter(function (e) { return e && (e.media === 'TV' || e.media === 'ONA') && (e.kitsu || e.anilist || e.myanimelist); });
      if (n < 2 || tv.length < n) return l;
      if (tv.some(function (e) { return e['themoviedb-season'] === n; })) return l;
      var key = function (e) { return Number(e.anilist || e.myanimelist || e.kitsu || 0); };
      var pick = tv.slice().sort(function (a, b) { return key(a) - key(b); })[n - 1];
      return l.map(function (e) {
        if (e !== pick) return e;
        var c = {};
        for (var k in e) c[k] = e[k];
        c['themoviedb-season'] = n;
        return c;
      });
    })(list, s);
    list.forEach(function (e) {
      if (!e || !(e.kitsu || e.anilist || e.myanimelist)) return;
      if (mediaType === 'movie') {
        if (e.media === 'MOVIE') out.push({ mal: e.myanimelist, anilist: e.anilist, kitsu: e.kitsu, episode: 1 });
      } else if ((e.media === 'TV' || e.media === 'ONA') && (e['themoviedb-season'] === s || (e['themoviedb-season'] == null && s === 1))) {
        out.push({ mal: e.myanimelist, anilist: e.anilist, kitsu: e.kitsu, episode: ep });
      }
    });
    return out;
  }
  return [];
}

/** -> { titles: [...], year } from AniList (Kitsu REST as a fallback for kitsu-only ids). */
async function infoFor(t) {
  var titles = [], year = 0;
  function add(x) { if (x && titles.indexOf(x) === -1) titles.push(x); }
  if (t.anilist || t.mal) {
    try {
      var q = 'query($id:Int){Media(' + (t.anilist ? 'id:$id' : 'idMal:$id') + ',type:ANIME){title{english romaji}seasonYear startDate{year}}}';
      var res = await fetch('https://graphql.anilist.co', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
        body: JSON.stringify({ query: q, variables: { id: Number(t.anilist || t.mal) } })
      });
      if (res.ok) {
        var j = await res.json();
        var md = j && j.data && j.data.Media;
        if (md) { add(md.title && md.title.english); add(md.title && md.title.romaji); year = md.seasonYear || (md.startDate && md.startDate.year) || 0; }
      }
    } catch (e) {}
  }
  if (!titles.length && t.kitsu) {
    try {
      var k = await getJson('https://kitsu.io/api/edge/anime/' + t.kitsu, { Accept: 'application/vnd.api+json' });
      var a = (k && k.data && k.data.attributes) || {};
      add(a.titles && a.titles.en); add(a.canonicalTitle); add(a.titles && a.titles.en_jp);
      year = Number(String(a.startDate || '').slice(0, 4)) || 0;
    } catch (e) {}
  }
  return { titles: titles, year: year };
}

function norm(s) { return String(s || '').toLowerCase().replace(/&/g, 'and').replace(/[^a-z0-9]+/g, ''); }
function stripSeason(s) { return String(s).replace(/\s*(season\s*\d+|\d+(st|nd|rd|th)\s+season|part\s*\d+|cour\s*\d+)\s*$/i, '').trim(); }

/** The page embeds JSON as a JS string literal ('"' quotes, '\\\/' slashes): undo the string escaping. */
function unescapeJs(s) {
  return String(s).replace(/\\(u[0-9a-fA-F]{4}|.)/g, function (_, c) { return c.length === 5 ? String.fromCharCode(parseInt(c.slice(1), 16)) : c; });
}

async function search(q) {
  var res = await fetch(BASE + '/anime?search=' + encodeURIComponent(q) + '&sort=title-asc', { headers: HEADERS });
  if (!res.ok) return [];
  var html = await res.text();
  var m = html.match(/items:\s*JSON\.parse\('(\[[\s\S]*?\])'\)/);
  if (!m) return [];
  try { var arr = JSON.parse(unescapeJs(m[1])); return Array.isArray(arr) ? arr : []; } catch (e) { return []; }
}
function aliases(it) {
  var out = [it.main_title];
  var tl = it.title_list || {};
  Object.keys(tl).forEach(function (k) { out.push(tl[k]); });
  return out.map(norm).filter(Boolean);
}

async function findEntry(info, wantMovie) {
  var wanted = info.titles.map(norm);
  var bases = [];
  info.titles.forEach(function (t) { var b = stripSeason(t); if (norm(b) && bases.indexOf(b) === -1) bases.push(b); });
  var queries = info.titles.concat(bases.filter(function (b) { return info.titles.indexOf(b) === -1; })).slice(0, 4);
  for (var i = 0; i < queries.length; i++) {
    var items = [];
    try { items = await search(queries[i]); } catch (e) {}
    if (wantMovie) items = items.filter(function (x) { return /movie/i.test(x.type || ''); });
    var exact = items.filter(function (it) { var al = aliases(it); return wanted.some(function (w) { return al.indexOf(w) !== -1; }); });
    if (exact.length) {
      var yr = exact.filter(function (it) { return info.year && Number(it.start_year) === info.year; });
      return (yr[0] || exact[0]);
    }
    // season/cour entries use the franchise title ("Jujutsu Kaisen (2023)"): accept a base-title hit only on a year match
    var bn = norm(queries[i]);
    var byYear = items.filter(function (it) {
      return info.year && Number(it.start_year) === info.year && aliases(it).some(function (a) { return a.indexOf(bn) === 0; });
    });
    if (byYear.length) return byYear[0];
  }
  return null;
}

async function episodeStream(slug, ep) {
  var res = await fetch(BASE + '/anime/' + slug + '/' + ep, { headers: HEADERS });
  if (!res.ok) return null;
  var html = await res.text();
  var m = html.match(/vidstackPlayer\(JSON\.parse\('([\s\S]*?)'\)/);
  if (!m) return null;
  var data;
  try { data = JSON.parse(unescapeJs(m[1])); } catch (e) { return null; }
  if (!data || !/^https?:/.test(String(data.src || ''))) return null;
  return data;
}

function langCode(label) {
  var l = String(label || '').toLowerCase();
  var map = [['english', 'en'], ['japanese', 'ja'], ['german', 'de'], ['spanish', 'es'], ['french', 'fr'], ['portuguese', 'pt'], ['italian', 'it'], ['arabic', 'ar'], ['russian', 'ru'], ['indonesian', 'id'], ['hindi', 'hi'], ['korean', 'ko'], ['chinese', 'zh']];
  for (var i = 0; i < map.length; i++) if (l.indexOf(map[i][0]) !== -1) return map[i][1];
  return l.slice(0, 2) || 'und';
}

/** Reads the master playlist: audio group names (Japanese / English / German) and the best video height. */
async function probeMaster(url) {
  var out = { audio: [], height: 0 };
  try {
    var res = await fetch(url, { headers: { 'User-Agent': UA } });
    if (!res.ok) return out;
    var txt = await res.text();
    var re = /#EXT-X-MEDIA:TYPE=AUDIO[^\n]*?NAME="([^"]+)"/g, m;
    while ((m = re.exec(txt)) !== null) if (out.audio.indexOf(m[1]) === -1) out.audio.push(m[1]);
    var rr = /RESOLUTION=\d+x(\d+)/g;
    while ((m = rr.exec(txt)) !== null) out.height = Math.max(out.height, Number(m[1]));
  } catch (e) {}
  return out;
}

async function getStreams(tmdbId, mediaType, season, episode) {
  try {
    var targets = await resolveTargets(tmdbId, mediaType, season, episode);
    for (var i = 0; i < targets.length; i++) {
      var t = targets[i];
      var info = await infoFor(t);
      if (!info.titles.length) continue;
      var entry = await findEntry(info, mediaType === 'movie');
      if (!entry) continue;
      var data = await episodeStream(entry.slug, Number(t.episode) || 1);
      if (!data) continue;
      var probe = await probeMaster(data.src);
      var subs = [];
      (data.subtitles || []).forEach(function (s) {
        if (!s || !s.file) return;
        var label = String(s.title || s.language || 'Subtitle');
        subs.push({ id: 'anizone-sub-' + subs.length, url: String(s.file), lang: String(s.language || langCode(label)).slice(0, 2).toLowerCase(), label: label, headers: { 'User-Agent': UA } });
      });
      subs.sort(function (a, b) { return (b.lang === 'en') - (a.lang === 'en'); });
      var audio = probe.audio.length ? probe.audio : ['Japanese'];
      var multi = audio.length > 1;
      var q = probe.height ? probe.height + 'p' : 'Auto';
      return [{
        name: 'AniZone · ' + (multi ? 'Multi-audio' : audio[0]) + ' · ' + q,
        title: 'AniZone · ' + audio.join(' + ') + ' · HLS',
        url: data.src,
        quality: q,
        // "Multi-audio" + the group names: StreamLanguage detects the MULTI kind, so the Sub/Dub picker treats it as both
        language: multi ? 'Multi-audio (' + audio.join(' + ') + ')' : audio[0],
        provider: 'AniZone',
        type: 'hls',
        headers: { 'User-Agent': UA },
        subtitles: subs
      }];
    }
    return [];
  } catch (e) {
    console.log('[cinemaos-anizone] ' + (e && e.message ? e.message : e));
    return [];
  }
}

module.exports = { getStreams: getStreams };
