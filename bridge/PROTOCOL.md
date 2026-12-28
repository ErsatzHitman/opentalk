# Protocol of the Rune bridge

Version 3. Six C functions carry batches of commands one way and single events the other.
`src/wire.rs` reads and writes these bytes; a test there builds every line of the tables below and
refuses every number that is not in them.

New numbers go to the end of their table, and `rb_abi_version` goes up with them.

## Functions

```c
uint32_t rb_abi_version(void);
int32_t  rb_run(const uint8_t *options, size_t n);
int64_t  rb_submit(const uint8_t *batch, size_t n);
int64_t  rb_live(const uint8_t *entries, size_t n);
int64_t  rb_next_event(uint8_t *out, size_t cap, int64_t timeout_ms);
void     rb_wake(void);
```

`rb_run` blocks the main thread until the command `quit`. Standard error says why it ended with
anything but 0:

| Code | Meaning |
|---|---|
| 0 | `quit` |
| 1 | the UI could not start (no display, no graphics driver) or ended by itself (the window system is gone) |
| 2 | options of another version or broken ones, or the UI runs already |
| 3 | an internal error; the text leaves out what the program had sent |

When the X server is lost, `rb_run` cannot return: Xlib ends the process with exit code 1. Before
that `rb_next_event` says -1 and the other threads have until their `quit`, at most 5 s. A SIGTERM
that the process sends itself (GLib does, for a lost session bus) is ignored on Linux, unless the
program has a handler of its own.

`rb_submit`, from any thread, takes a batch whole or not at all: 0, or `-1 - offset` of the first
byte that is wrong. Commands sent before `rb_run` wait for it. Once the UI has ended every batch is
accepted and dropped with 0, `quit` included.

`rb_live`, from any thread, sets live values without a tree: `n / 12` entries of `u32 id, f32 a,
f32 b`. 0, or -1.

`rb_next_event` waits up to `timeout_ms`, for ever when it is negative. Above 0: the length of the
event in `out`. 0: time out, or `rb_wake`. -1: the UI has ended and no event is left. `-2 - length`:
`out` is too small, and the event is still there. Of a run of drags, sizes, places and row ranges
only the last is kept.

A panic inside one of these three gives the smallest `int64_t`, which cannot be an offset or a
length.

## Bytes

Little-endian, no padding. `str` and `bytes` are `u32 length` and the data; `str` must be UTF-8.
Lengths are points, times seconds, angles radians clockwise. Not-a-number and infinity are refused.

| Type | Bytes |
|---|---|
| `color` | `u32` 0xRRGGBBAA |
| `spring` | `f32 duration, f32 bounce`; bounce from -1 to 1, both excluded; 0 does not overshoot. A spring of angular speed w and damping z has duration 2 pi / w and bounce 1 - z |
| `curve` | `f32 duration, f32 delay, f32*4 x1 y1 x2 y2, u8 flags`: a CSS cubic bezier. Flag 1: turning back half way takes less time |
| `stops` | `u8 n, n * (f32 at, color)` |
| `smooth` | `u8` 0, or 1 and a `spring`, or 2 and a `curve` |
| `place` | `u8 kind, f32*4`: 0 edge (0 top 1 bottom, margin, 0 centre 1 start 2 end, inset), 1 point (x, y on the display), 2 beside the tray icon (gap), 3 centre, 4 at the pointer (dx, dy) |
| `picture` | `u32 width, u32 height, bytes rgba`, not premultiplied |
| `items` | `u32 n, n * (u32 id, str label, u8 flags)`: no label is a separator; flags 1 disabled, 2 checked, 4 has a check mark (tray) |
| `node` | see below |

A `display` byte is 0 for the primary display, 1 for the one under the pointer, and from 2 up a
number of the `displays` list, counted from 2. Edges leave out panels, Dock and menu bar.

### Options

`u32 version, u8 headless, u8 accessory, u8 x11 overlays, str app id, str name, str sans, str mono,
u32 n, n * bytes font`.

`accessory`: no Dock icon on macOS. `x11 overlays`: on Wayland without layer-shell (GNOME) overlays
that take no keys use the X server there is, because an ordinary window there cannot place itself or
stay on top. `sans` and `mono` are CSS family lists; empty keeps Rune's own.

## Nodes

A node is its number, its payload, then properties and child nodes in any order, then 0. At most 128
deep. A row of a list may not hold an input.

| No. | Node | Payload |
|---|---|---|
| 1 | row | |
| 2 | column | |
| 3 | box | |
| 4 | text | `str text` |
| 5 | icon | `u32 id, f32 size` |
| 6 | picture | `u32 id` |
| 7 | input; needs a key, under which text, caret and undo stay in the bridge | `str text` |
| 8 | list; no children, its rows come from the store | `u32 store, f32 row height` |
| 9 | live shape | `u32 id` |

## Properties

| No. | Property | Payload |
|---|---|---|
| 16 | width | `f32 points` |
| 17 | height | `f32 points` |
| 18 | full width | |
| 19 | full height | |
| 20 | share of the space that is left | `f32 share` |
| 21 | may be narrower than its content | |
| 22 | least width | `f32 points` |
| 23 | greatest width | `f32 points` |
| 24 | least height | `f32 points` |
| 25 | greatest height | `f32 points` |
| 26 | padding | `f32*4 left top right bottom` |
| 27 | margin | `f32*4 left top right bottom` |
| 28 | gap between children | `f32 points` |
| 29 | children across: 0 start 1 centre 2 end 3 stretch 4 baseline | `u8 align` |
| 30 | children along: 0 start 1 centre 2 end 3 space between | `u8 align` |
| 31 | itself across: 0 start 1 centre 2 end | `u8 align` |
| 32 | out of the flow, at these distances from the parent's sides; mask 1 left 2 top 4 right 8 bottom | `u8 mask, f32*4 left top right bottom` |
| 33 | children wrap into lines | |
| 34 | width as a part of the parent's | `f32 fraction` |
| 40 | fill | `color fill` |
| 41 | border | `f32 width, color line` |
| 42 | corner radius | `f32 points` |
| 43 | continuous corners | |
| 44 | shadow | `f32*4 x y blur spread, color shade` |
| 45 | gradient from top to bottom | `color top, color bottom` |
| 46 | opacity | `f32 opacity` |
| 47 | cuts children off at its own shape | |
| 48 | the system's material: 0 glass 1 popover 2 sidebar 3 backdrop | `u8 material` |
| 49 | blur of what this window draws behind it | `f32 points` |
| 50 | blur of itself | `f32 points` |
| 51 | conic gradient; angle 0 is up | `f32 angle, stops stops` |
| 52 | turns the conic gradient for ever | `f32 period` |
| 53 | opacity to and fro for ever | `f32 period, f32 low, f32 high` |
| 54 | origin of scale and rotation, as parts of its size | `f32 x, f32 y` |
| 55 | rotation | `f32 angle` |
| 56 | radial gradient; centre as parts of its size | `f32 x, f32 y, f32 radius x, f32 radius y, stops stops` |
| 57 | shadow inside its edge | `f32*4 x y blur spread, color shade` |
| 58 | scale of it and all in it, without moving others | `f32 scale` |
| 59 | shift of it and all in it, without moving others | `f32 x, f32 y` |
| 60 | font; line height 0 is the font's own; flags 1 monospace 2 italic | `f32 size, f32 weight, f32 line height, f32 tracking, u8 flags` |
| 61 | text colour | `color text` |
| 62 | one line, cut off with an ellipsis | |
| 63 | wraps | |
| 64 | most lines | `u32 lines` |
| 65 | text: 0 start 1 centre 2 end | `u8 align` |
| 66 | can be selected | |
| 70 | fill under the pointer | `color fill` |
| 71 | fill while pressed | `color fill` |
| 72 | border under the pointer | `color line` |
| 73 | scale while pressed | `f32 scale` |
| 74 | ring when it has keys | `f32 width, f32 offset, color line` |
| 75 | pointer: 0 arrow 1 hand 2 text 3 grab 4 grabbing 5 not allowed | `u8 pointer` |
| 80 | key: names a node for commands, and keeps it the same node from tree to tree | `str key` |
| 81 | ARIA role | `str role` |
| 82 | accessible name | `str text` |
| 83 | tooltip | `str text` |
| 84 | checked | `u8 on` |
| 85 | expanded | `u8 on` |
| 86 | range | `f32 value, f32 low, f32 high` |
| 87 | changes are read out | |
| 88 | heading | |
| 90 | press | `u64 token` |
| 91 | press of the other button | `u64 token` |
| 92 | pointer comes and goes | `u64 token` |
| 93 | drag | `u64 token` |
| 94 | Return in a field | `u64 token` |
| 95 | text of a field changed | `u64 token` |
| 96 | keys come and go | `u64 token` |
| 97 | Escape | `u64 token` |
| 98 | any key, but of those pressed in a field only what it has no use for, Up on its first line, Down on its last and, not on a Mac, Alt+Left; `swallow`: nobody else gets it | `u64 token, u8 swallow` |
| 99 | double press | `u64 token` |
| 100 | step up or down (arrow keys on a slider) | `u64 token` |
| 101 | rows of a list that are in sight | `u64 token` |
| 110 | disabled | `u8 on` |
| 111 | can have keys | |
| 112 | scrolls up and down | |
| 113 | dragging it moves the window; a press that moves an overlay by 5 points is no press | |
| 114 | takes the pointer in input mode 1 | |
| 115 | modal: keeps the keys inside; the token comes back when it should go | `u64 token` |
| 116 | beside the node with this key: side 0 top 1 bottom 2 left 3 right, align 0 start 1 centre 2 end | `str key, u8 side, u8 align, f32 gap` |
| 117 | pressed by Return | |
| 118 | gets keys when it appears | |
| 119 | not reached with Tab | |
| 120 | a press leaves the keys where they are | |
| 121 | stays at the top while its parent scrolls | |
| 122 | no pointer, no keys, not read out | |
| 130 | spring for the layout and colours of it and all in it | `spring spring` |
| 131 | how it comes and goes: from and to this shift and scale; flags 1 fades 2 leaves the layout at once | `u8 flags, f32 x, f32 y, f32 scale, spring in, spring out` |
| 132 | it and all in it change at once | |
| 133 | curve for its own place, size, opacity, shift, scale, rotation, blur, text colour, hover and press look | `curve curve` |
| 134 | as 131, with curves | `u8 flags, f32 x, f32 y, f32 scale, curve in, curve out` |
| 135 | from one look to the other and back for ever, half a period each, eased; a look is opacity, scale, x, y | `f32 period, f32 delay, f32*4 x1 y1 x2 y2, f32*4 from, f32*4 to` |
| 140 | bound to a live value: 1 height 2 height fraction 3 width fraction 4 opacity 5 shift (a, b) 6 rotation 7 scale 8 angle of 51 9 part of a line drawn (a, b) 10 range value 20 text | `u8 what, u32 id, smooth smooth` |
| 150 | placeholder | `str text, color text` |
| 151 | hides what is typed | |
| 152 | one line | |
| 153 | Return begins a new line | |
| 154 | revision; a higher one sets the text again | `u32 revision` |
| 155 | most characters | `u32 length` |

Without 130, 131, 133 or 134 a node changes, comes and goes at once. Colours take the spring of 130
and else Rune's own short one.

## Commands

| No. | Command | Payload |
|---|---|---|
| 1 | open; kind 0 window 1 overlay; size 0 is no least size | `u32 window, u8 kind, str title, f32 width, f32 height, f32 least width, f32 least height, u32 flags, place place, u8 display` |
| 2 | tree; `at once`: nothing in it moves or fades | `u32 window, u32 serial, u8 at once, node root` |
| 3 | show | `u32 window, u8 with keys` |
| 4 | hide | `u32 window` |
| 5 | close | `u32 window` |
| 6 | move | `u32 window, place place, u8 display` |
| 7 | resize | `u32 window, f32 width, f32 height` |
| 8 | pointer: 0 passes through 1 only nodes with 114 2 all of it | `u32 window, u8 mode` |
| 9 | keys to the node with this key | `u32 window, str key` |
| 10 | scroll it into sight | `u32 window, str key` |
| 11 | title | `u32 window, str title` |
| 20 | a list has new rows, none known yet; the most is a million | `u32 store, u32 rows` |
| 21 | one row | `u32 store, u32 row, str key, node root` |
| 30 | icon | `u32 id, str svg` |
| 31 | picture | `u32 id, picture picture` |
| 32 | live text | `u32 id, str text` |
| 33 | live shape | `u32 id, bytes ops` |
| 34 | forget: 0 live values 1 texts 2 shapes 3 icons 4 pictures 5 lists, from and to included | `u8 what, u32 from, u32 to` |
| 40 | tray icon; `template`: only its alpha counts, macOS and Windows colour it for their bar; `menu on press` stays as the first one said | `picture picture, u8 template, str tooltip, items menu, u8 menu on press` |
| 41 | tray icon looks pressed | `u8 on` |
| 42 | shortcut for the whole system, told when it goes down and up; no chord gives it back | `u32 id, str chord, str desktop id, str description` |
| 50 | copy; `secret` is hidden from clipboard histories and gone after a minute | `str text, u8 secret` |
| 51 | read the clipboard | `u32 request` |
| 52 | list the displays | `u32 request` |
| 53 | open an address in the browser | `str url` |
| 54 | notification | `str id, str title, str body, u8 sound` |
| 55 | native menu; none on Linux | `u32 window, f32 x, f32 y, items menu` |
| 56 | colours: 0 the system's 1 light 2 dark | `u8 scheme` |
| 57 | quit | |
| 58 | read out | `u32 window, str text` |
| 59 | macOS: open the picker for emoji and symbols; what is picked is typed | |

Flags of `open`: 1 hidden, 2 transparent, 4 borderless, 8 on top, 16 resizable, 32 not in captures,
64 follows the pointer to another display, 128 may take keys, 256 not in the taskbar, 512 as high as
its content, 1024 tells of presses outside it (Wayland; elsewhere it loses the keys). An overlay is
always transparent, borderless and on top, so 2 to 16 and 256 are for windows, 64 and 1024 for
overlays.

Ops of a live shape: `1` move `f32 x, f32 y`; `2` line `f32 x, f32 y`; `3` cubic `f32*6`; `4` close;
`5` fill `color`; `6` stroke `f32 width, color`. 5 and 6 paint the path so far and begin a new one.

### Headless only

Each answers with event 90. A run with windows refuses them.

| No. | Command | Payload |
|---|---|---|
| 90 | let time pass | `u32 request, f32 seconds` |
| 91 | press; button 0 or 1 | `u32 request, u32 window, str key, u8 button` |
| 92 | type | `u32 request, u32 window, str text` |
| 93 | one key, with the modifiers of event 9 held | `u32 request, u32 window, str name, u8 modifiers` |
| 94 | wheel; below 0 goes down the content | `u32 request, u32 window, str key, f32 dy` |
| 95 | pointer over it | `u32 request, u32 window, str key` |
| 96 | picture of the window as PNG | `u32 request, u32 window, str path` |
| 97 | what a screen reader sees, as JSON | `u32 request, u32 window` |
| 98 | drag | `u32 request, u32 window, str key, f32 dx, f32 dy` |
| 99 | dark, scale, reduced motion | `u32 request, u8 dark, f32 scale, u8 reduced` |
| 100 | an item of the open menu, or 0 for a press on the tray icon | `u32 request, u32 item` |
| 101 | an event as it stands, for what no test can bring about | `u32 request, bytes event` |
| 102 | whose shortcuts the keys mean: 0 this system's 1 Windows 2 macOS 3 Linux | `u32 request, u8 system` |

The clipboard is one of its own, which fields copy to and paste from as well.

## Events

`u8 number, u32 window, u64 token`, then the payload.

| No. | Event | Payload |
|---|---|---|
| 1 | press | `u32 clicks` |
| 2 | press of the other button, in window coordinates | `f32 x, f32 y` |
| 3 | pointer over it | `u8 on` |
| 4 | drag; phase 0 down 1 move 2 up; inside the node, since the press, size of the node | `u8 phase, f32 x, f32 y, f32 dx, f32 dy, f32 width, f32 height` |
| 5 | Return in a field | `str text` |
| 6 | the whole new text of a field | `str text` |
| 7 | has keys | `u8 on` |
| 8 | Escape | |
| 9 | key; 1 Shift 2 Ctrl 4 Alt or Option 8 Command on a Mac 16 the Windows key elsewhere. A character with the key of shortcuts, Command on a Mac and Ctrl elsewhere, is `cmd:` and the small letter | `u8 modifiers, str name` |
| 10 | step | `i32 by` |
| 11 | rows in sight, the last one excluded | `u32 from, u32 to` |
| 12 | a modal should go | |
| 20 | window: 0 closed, by command 5 or by the user, after which its number is free 1 shown 2 hidden 3 got keys 4 lost keys 5 pressed outside | `u8 state, str note` |
| 21 | size, scale, corner on the desktop in pixels | `f32 width, f32 height, f32 scale, i32 x, i32 y` |
| 22 | what is possible: 0 no 1 yes 2 not known yet 3 yes, but nothing shows through (X11 without a compositor; `overlay` of an overlay only). Window 0: here, at the start and when more is known. Else: for this overlay, once it was shown. `overlay`: stays on top and lets clicks through | `u8 tray, u8 overlay, u8 position, u8 blur` |
| 23 | an overlay cannot be shown, or a window cannot be made | `str why` |
| 24 | where it is: number in the `displays` list, points from that display's top left; `dragged`: by the user | `u32 display, f32 x, f32 y, u8 dragged` |
| 30 | press on the tray icon; its place in pixels, zeros if nobody says | `i32*4 x y width height` |
| 31 | menu item; the token is its id, window 0 is the tray, id 0 nothing | |
| 32 | something shows the tray icon | `u8 on` |
| 33 | no tray icon | `str why` |
| 34 | shortcut; the window is its id | `u8 down` |
| 35 | shortcut refused; the window is its id | `str why` |
| 40 | clipboard; the token is the request; `on`: there was text | `u8 on, str text` |
| 41 | displays; the token is the request, or 0: they changed | `str json` |
| 42 | colours and motion of the system | `u8 dark, u8 reduced` |
| 43 | an address was opened with the app | `str url` |
| 44 | notification clicked | `str id` |
| 45 | macOS asks whether the app may end; `quit` says yes, which happens by itself after 4 s | `u8 session ends` |
| 46 | macOS: the app was opened again while it runs | `u8 has windows` |
| 90 | answer to a test command; the token is the request | `u8 ok, str text` |
| 91 | a command was refused; the token is its window, or 0 | `str why` |

Displays: `[{"name","x","y","w","h","scale","primary","work":[x,y,w,h]}]` in pixels.

## What the systems cannot do

- Wayland does not say where a window is, so event 24 comes only for overlays, and the corner in
  event 21 is otherwise 0, 0. Where the compositor picks the display (1, or flag 64) nobody says
  which, and the first one stands for it.
- On Wayland without layer-shell (GNOME) an overlay is an ordinary window that the compositor places,
  and event 22 says so, unless it takes no keys and `x11 overlays` is on.
- On X11 a new window is told to be at 0, 0 until the window manager has placed it.
- Linux trays do not say where the icon is: a popup beside it goes to the corner on the panel's side.
- There is no native menu on Linux: command 55 is refused, and a program opens an overlay at the
  pointer.
