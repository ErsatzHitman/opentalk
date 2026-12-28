// Runs in `osascript -l JavaScript - get|pause|resume` (see media_mac.rs), which puts
// `const OWNER = null | {pid, bundle, title};` in front. Answers one line of JSON, {r, now}.
// Apple's own osascript may still ask MediaRemote what is playing; other apps may not (macOS 15.4+).
ObjC.import('Foundation');
function run(argv) {
  const answer = (r, now) => JSON.stringify({r, now});
  const framework = $.NSBundle.bundleWithPath('/System/Library/PrivateFrameworks/MediaRemote.framework');
  if (framework.isNil() || !framework.load) return answer('unavailable');
  const Request = $.NSClassFromString('MRNowPlayingRequest');
  if (Request.isNil()) return answer('unavailable');
  const gone = x => !x || x.isNil();
  // The one app macOS regards as playing (or paused) now, or null.
  const read = () => {
    const path = Request.localNowPlayingPlayerPath;
    if (gone(path) || gone(path.client)) return null;
    const item = Request.localNowPlayingItem;
    const info = gone(item) ? null : item.nowPlayingInfo;
    const title = gone(info) ? null : info.objectForKey('kMRMediaRemoteNowPlayingInfoTitle');
    return {
      pid: Number(path.client.processIdentifier),
      bundle: String(ObjC.unwrap(path.client.bundleIdentifier) || ''),
      title: gone(title) ? '' : String(ObjC.unwrap(title)),
      playing: Request.localIsPlaying,
    };
  };
  const now = read();
  if (!now || !(now.pid > 0)) return answer('none');
  // A missing method reads as undefined: that must never count as "paused".
  if (typeof now.playing !== 'boolean') return answer('unavailable');
  if (argv[0] === 'get') return answer('state', now);
  const play = argv[0] === 'resume';
  if (now.playing === play) return answer('nothing', now);
  if (play && !(OWNER && now.pid === OWNER.pid && now.bundle === OWNER.bundle && now.title === OWNER.title)) return answer('not-ours', now);
  ObjC.bindFunction('MRMediaRemoteSendCommand', ['bool', ['int', 'id']]);
  // 0 = play, 1 = pause. Never 2 (toggle), and never play without an owner: that opens Music.
  $.MRMediaRemoteSendCommand(play ? 0 : 1, $());
  // macOS 27 drops the command when its sender exits at once, and the call's own answer proves
  // nothing: stay until the player has followed.
  for (let i = 0; i < 100; i++) {
    $.NSRunLoop.currentRunLoop.runUntilDate($.NSDate.dateWithTimeIntervalSinceNow(0.01));
    const s = read();
    if (!s || s.pid !== now.pid) break;
    if (s.playing === play) return answer('done', now);
  }
  return answer('unconfirmed', now);
}
