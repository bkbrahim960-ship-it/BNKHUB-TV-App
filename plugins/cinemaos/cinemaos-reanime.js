/**
 * CinemaOS - Reanime (reanime.wtf) anime (Nuvio QuickJS plugin).
 * Dual-audio MKV (sub and dub entries point at the same file; BD / DVD rips, often 1 GB+). Flow:
 *  id (kitsu:/anilist:/mal:/TMDB via arm.haglund.dev) -> AniList id
 *  -> reanime.wtf/api/flix/<anilistId>/<ep> (servers -> flixcloud.cc/e/<aid>)
 *  -> flixcloud.cc/d/<aid>/__data.json (SvelteKit "devalue" array: fileId, base, token JWT)
 *  -> <base>/download/<fileId>?token=<jwt> (302 to a signed dl.spacedl.top MKV; ExoPlayer follows it).
 * The JWT carries client_ip, so it only plays from the device that asked: keep this plugin on-device.
 * Host notes: no timers, 1 MB response cap.
 */
var ARM = 'https://arm.haglund.dev/api/v2';
var API = 'https://reanime.wtf';
var UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36';

async function getJson(url, headers) {
  var res = await fetch(url, { headers: headers || { Accept: 'application/json' } });
  if (!res.ok) throw new Error('HTTP ' + res.status + ' ' + url);
  return await res.json();
}

/** -> [{ anilist, episode }] candidates, best first (Reanime is keyed by AniList id). */
async function resolveTargets(tmdbId, mediaType, season, episode) {
  var id = String(tmdbId || '').trim();
  var ep = Number(episode) || 1;
  var m = id.match(/^(kitsu|anilist|mal|myanimelist):(\d+)/i);
  if (m) {
    var src = m[1].toLowerCase() === 'mal' ? 'myanimelist' : m[1].toLowerCase();
    if (src === 'anilist') return [{ anilist: Number(m[2]), episode: ep }];
    var r = await getJson(ARM + '/ids?source=' + src + '&id=' + m[2]);
    return r && r.anilist ? [{ anilist: r.anilist, episode: ep }] : [];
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
      if (!e || !e.anilist) return;
      if (mediaType === 'movie') { if (e.media === 'MOVIE') out.push({ anilist: e.anilist, episode: 1 }); }
      else if ((e.media === 'TV' || e.media === 'ONA') && (e['themoviedb-season'] === s || (e['themoviedb-season'] == null && s === 1))) out.push({ anilist: e.anilist, episode: ep });
    });
    return out;
  }
  return [];
}

/** SvelteKit devalue: data[0] is the root object whose values are indexes into the same array. */
function devalue(arr, idx, depth) {
  var v = arr[idx];
  if ((depth || 0) > 4 || v === null || typeof v !== 'object' || Array.isArray(v)) return v;
  var o = {};
  Object.keys(v).forEach(function (k) { o[k] = devalue(arr, v[k], (depth || 0) + 1); });
  return o;
}

async function resolveEmbed(link) {
  var aid = (String(link).match(/\/e\/([A-Za-z0-9]+)/) || [])[1];
  if (!aid) return null;
  var res = await fetch('https://flixcloud.cc/d/' + aid + '/__data.json', { headers: { 'User-Agent': UA, Referer: 'https://flixcloud.cc/e/' + aid + '?v=1' } });
  if (!res.ok) return null;
  var j = await res.json();
  var data = null;
  (j.nodes || []).forEach(function (n) { if (n && Array.isArray(n.data) && !data) data = n.data; });
  if (!data) return null;
  var root = devalue(data, 0, 0);
  var video = root && root.video, dl = root && root.download;
  if (!video || !dl || !video.fileId || !dl.base || !dl.token) return null;
  return {
    url: dl.base + '/download/' + video.fileId + '?token=' + dl.token,
    filename: String(video.filename || ''), size: String(video.sizeHuman || ''),
    resolution: String(video.resolution || ''), codec: String(video.codec || '')
  };
}

async function getStreams(tmdbId, mediaType, season, episode) {
  try {
    var targets = await resolveTargets(tmdbId, mediaType, season, episode);
    for (var i = 0; i < targets.length; i++) {
      var t = targets[i];
      var fx = await getJson(API + '/api/flix/' + t.anilist + '/' + t.episode, { 'User-Agent': UA, Accept: 'application/json', Referer: API + '/' });
      var servers = (fx && fx.servers) || [];
      // sub and dub entries share one dual-audio file: resolve each distinct embed once
      var types = {}, order = [];
      servers.forEach(function (s) {
        if (!s || !s.dataLink) return;
        if (!types[s.dataLink]) { types[s.dataLink] = {}; order.push(s.dataLink); }
        types[s.dataLink][String(s.dataType || 'sub')] = 1;
      });
      var out = [];
      for (var k = 0; k < order.length && k < 2; k++) {
        var r = null;
        try { r = await resolveEmbed(order[k]); } catch (e) {}
        if (!r) continue;
        var dual = !!(types[order[k]].sub && types[order[k]].dub);
        var q = /^\d{3,4}p$/i.test(r.resolution) ? r.resolution.toLowerCase() : 'Auto';
        out.push({
          name: 'Reanime · ' + (dual ? 'Dual audio' : 'Sub') + ' · ' + q,
          title: 'Reanime · ' + (r.filename.replace(/\.mkv$/i, '').replace(/_/g, ' ') || 'MKV'),
          url: r.url,
          quality: q,
          size: r.size || undefined,
          language: dual ? 'Dual audio (Japanese + English)' : 'Japanese',
          provider: 'Reanime',
          type: 'mkv',
          headers: { 'User-Agent': UA }
        });
      }
      if (out.length) return out;
    }
    return [];
  } catch (e) {
    console.log('[cinemaos-reanime] ' + (e && e.message ? e.message : e));
    return [];
  }
}

module.exports = { getStreams: getStreams };
