// Embedded host. Media and signaling stay in Android. Only frame metadata and
// validated desktop commands cross this boundary. All messages are JSON values.
const pending = new Map(), alarms = new Map();
let serial = 0, stream, session, picture;
function setTimeout(callback, ms) {
  const id = ++serial;
  alarms.set(id, callback);
  alarm(id, ms);
  return {id, unref() {}};
}
function clearTimeout(timer) {
  if (timer && alarms.delete(timer.id)) cancelAlarm(timer.id);
}
class AbortController {
  signal = {aborted:false};
  abort() {
    this.signal.aborted = true;
    this.signal.cancel?.();
  }
}
const timers = {setTimeout(ms, _, {signal}) {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(resolve, ms);
    signal.cancel = () => { clearTimeout(timer); reject(Error('Cancelled')); };
  });
}};
const Buffer = {byteLength: utf8Size};
const console = {error(...args) { nativeLog(args.map(String).join(' ')); }};
function finish(error) {
  endCall(Boolean(error), error?.code === 'SKYDIVE_ACCESS', error?.code === 'SKYDIVE_LIMIT');
}
function call(_, {method, params}) {
  if (method === 'skydive_frame') return Promise.resolve(picture);
  if (method === 'skydive_key_frame' || method === 'skydive_stop') return Promise.resolve(true);
  if (method === 'skydive_open') return Promise.resolve({
    app:'phone', stream_id:randomUUID(), cursor:true, foreground:true, live_voice:voice, ink, tv,
  });
  const id = ++serial;
  return new Promise(resolve => {
    pending.set(id, resolve);
    dispatch(id, method, JSON.stringify(params));
  });
}
// The service only offers a macOS profile, so tell the model how this screen really works.
const TV_BRIEFING = 'Device note, no reply needed: this screen is an Android TV (Google TV), not a Mac. ' +
  'It is operated only with a TV remote\'s keys: clicking is turned off and will fail, and there is no hover, ' +
  'right-click menu or window management. ' +
  'The highlighted tile or button is the one the remote has selected. The arrow keys move that highlight one item ' +
  'per press and Return presses Select on it. Escape is the Back button and the Home key goes to the TV home screen. ' +
  'When you can count the steps to a target, send all the arrow presses together, then check the picture before ' +
  'pressing Return. When you cannot, press one arrow at a time and look after each. ' +
  'Menus usually sit at the left edge: press Left until the side menu opens, then Up or Down. ' +
  'Spotlight on this TV is invisible: nothing appears on screen when you press Cmd+Space, yet it is open and works. ' +
  'So always send Cmd+Space, the typed text and Return together in one batch, without looking at the picture in between, ' +
  'and never conclude Spotlight failed because nothing showed up. ' +
  'Always open apps with Spotlight instead of navigating menus: press Cmd+Space, type the app\'s exact ' +
  'name and press Return. It opens the app directly from any screen. ' +
  'Typing only works in a real text field, which brings up the TV\'s own keyboard (Gboard) across the bottom of the screen. ' +
  'To search inside an app, highlight its search field or button and press Return. If the TV\'s keyboard appears, ' +
  'type the words. Many TV apps instead show their own grid of letters with no real text field; typing and letter keys ' +
  'do nothing there, so spell the words by moving through the grid with the arrow keys and pressing Return on each letter. ' +
  'Count the steps from the highlighted letter to the next one and send those arrow presses together. ' +
  'Results usually appear after a few letters, so stop spelling once the result you want is shown. ' +
  'You CAN change this TV\'s volume, and you must do it whenever asked; never say you cannot. ' +
  'Use Spotlight: press Cmd+Space, type "volume up 3" or "volume down 2" (the number is how many steps, ' +
  'about 2 for a little, 5 for a lot) or "mute" or "unmute", then press Return. It works from any screen and does not ' +
  'change what is showing. Never open settings or quick panels for volume. ' +
  'To play or pause, use Spotlight the same way with "play" or "pause". Each one only ever plays or only ever pauses, ' +
  'so send it once and do not repeat it to check. Never press Space: it toggles and can undo itself. ' +
  'In most video players Left and Right skip back and forward. ' +
  'The viewer holds the remote too and may pause, play, skip or move around at any time. Whenever something changes ' +
  'that you did not do, the viewer did it on purpose: never undo it, and never press play again unless they ask you to ' +
  'again. Do what was asked once, then stop; do not keep watching to keep a video playing.';
let voice, ink, tv;
async function start(config) {
  ink = config.ink === true;
  tv = config.tv === true;
  voice = config.task === '';
  stream = await openSkydive('phone', call, undefined, {sessionId:randomUUID()}, finish);
  session = typedSession({
    voice, instruction:voice ? undefined : config.task,
    send:event => sendMessage(JSON.stringify(event)), close:finish,
    ready:() => {
      activate();
      if (voice && config.tv === true) {
        const apps = Array.isArray(config.apps) && config.apps.length
          ? ' Installed apps: ' + config.apps.slice(0, 80).join(', ') + '.' : '';
        session.append(TV_BRIEFING + apps).then(() => nativeLog('TV briefing delivered'),
          error => nativeLog('TV briefing failed: ' + error.message));
      }
    },
    redirect:stream.redirect, linkChanged:() => stream.redirect({forgetPictures:true}),
    commands:stream.receive, onLabel:stream.announce,
  });
  session.answer({session:{id:config.id},transport:{type:'webrtc',sdp:'native'}});
}
async function receiveNative({type, value, id}) {
  if (type === 'start') return start(value);
  if (type === 'alarm') {
    const fn = alarms.get(id);
    alarms.delete(id);
    fn?.();
  } else if (type === 'reply') {
    const resolve = pending.get(id);
    pending.delete(id);
    resolve?.(value);
  } else if (type === 'frame') {
    picture = {...value, mimeType:'video/avc',data:true};
    await stream.next({video:true});
  } else if (type === 'event') {
    await session.receive(value);
  } else if (type === 'interrupt') stream?.redirect({forgetPictures:true});
}
globalThis.pump = () => { receiveNative(JSON.parse(takeMessage())).catch(finish); };
