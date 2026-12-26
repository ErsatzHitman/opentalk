//! The macOS permissions page: the microphone, and control of the Mac (which the hotkey and pasting
//! need). Each shows its live state, one button that asks macOS or opens the right Settings pane, and
//! the steps for this macOS version. The host calls `tray::permissions_changed` when a permission
//! changes; the page then reads both again.
use super::kit::{button, group, note};
use crate::core::config::{Config, SttProviderId};
use crate::core::nav::{Route, Section};
use crate::core::{mac, secrets};
use crate::daemon::hotkey;
use crate::daemon::mac::permissions::{self, Control, Mic};
use crate::stt;
use crate::daemon::tray::page::{BtnStyle, Cx, Effect, Event, Icon, Item, ItemId, Lead, PageModel, Row, Tone, Trailing, Waker};

const ID_MIC: ItemId = 1;
const ID_MIC_BTN: ItemId = 2;
const ID_CONTROL: ItemId = 3;
const ID_CONTROL_BTN: ItemId = 4;
const ID_SPEECH_BTN: ItemId = 5;
const ROW_H: f32 = 44.0;

/// What the page shows, read from macOS.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Status {
    mic: Mic,
    control: Control,
    /// Name of the Settings pane that grants control.
    pane: &'static str,
    /// macOS 27.3+: no system prompt, and the user adds OpenTalk to the list by hand.
    by_hand: bool,
}

impl Status {
    fn read() -> Status {
        Status { mic: permissions::mic(), control: permissions::control(), pane: permissions::control_pane(), by_hand: mac::os_at_least(27, 3) }
    }

    fn complete(&self) -> bool {
        self.mic == Mic::Granted && self.control == Control::Full
    }
}

/// Whether a permission is missing (the Home row, and the popup staying open next to System Settings).
pub fn needed() -> bool {
    !Status::read().complete()
}

/// Whether dictations can be turned into text with the current settings.
fn speech_ready(cfg: &Config) -> bool {
    if stt::local::is_local(cfg) {
        return stt::local::selected(cfg).is_ok();
    }
    let creds = stt::credentials(cfg);
    if cfg.stt.provider == SttProviderId::Custom { creds.base_url.is_some() } else { creds.api_key.is_some() || secrets::waiting() }
}

/// The calls into macOS (a fake in tests).
struct Api {
    speech: fn(&Config) -> bool,
    read: fn() -> Status,
    ask_mic: fn(Waker),
    open_mic: fn(),
    ask_control: fn(),
    open_control: fn(),
}

const SYSTEM: Api = Api {
    speech: speech_ready,
    read: Status::read,
    ask_mic: |wake| permissions::request_mic(move |_| wake()),
    open_mic: permissions::open_mic_settings,
    ask_control: permissions::request_control,
    open_control: permissions::open_control_settings,
};

pub struct SetupPage {
    api: Api,
    now: Status,
    /// Speech-to-text is set up (read when the page opens or wakes).
    speech: bool,
}

impl SetupPage {
    pub fn boxed() -> Box<dyn PageModel> {
        Box::new(SetupPage { now: (SYSTEM.read)(), speech: false, api: SYSTEM })
    }
}

fn row(id: ItemId, icon: Icon, primary: &str, secondary: &str, badge: (&str, Tone)) -> Item {
    Item::Row(Row { lead: Lead::Icon(icon), secondary: secondary.into(), trailing: Trailing::Badge { text: badge.0.into(), tone: badge.1 }, ..Row::new(id, primary, ROW_H) })
}

impl PageModel for SetupPage {
    fn title(&self) -> String {
        "Permissions".into()
    }

    fn enter(&mut self, cx: &mut Cx) {
        self.now = (self.api.read)();
        self.speech = (self.api.speech)(cx.cfg);
    }

    fn wake(&mut self, cx: &mut Cx) {
        self.enter(cx);
    }

    fn items(&self, cx: &Cx) -> Vec<Item> {
        let s = self.now;
        let mut v = match (s.complete(), self.speech) {
            (true, true) => vec![Item::Banner { tone: Tone::Ok, text: format!("OpenTalk is ready. Press {} in any app and speak.", hotkey::label(&cx.cfg.hotkey)) }],
            (true, false) => vec![
                note("Permissions are set. One step is left: add a key for a speech-to-text service, or download a local model."),
                button(ID_SPEECH_BTN, "Set up speech-to-text", BtnStyle::Primary, true),
            ],
            (false, _) => vec![note("macOS lets you decide what OpenTalk may do. It needs two permissions to work.")],
        };

        v.push(group("Microphone"));
        let badge = match s.mic {
            Mic::Granted => ("Allowed", Tone::Ok),
            Mic::Denied => ("Not allowed", Tone::Err),
            Mic::NotAsked => ("Not asked yet", Tone::Warn),
        };
        v.push(row(ID_MIC, Icon::Mic, "Microphone", "Listens only while you dictate", badge));
        match s.mic {
            Mic::Granted => {}
            Mic::NotAsked => v.push(button(ID_MIC_BTN, "Allow microphone", BtnStyle::Primary, true)),
            Mic::Denied => {
                v.push(Item::Text("Turn on OpenTalk under Privacy & Security > Microphone.".into()));
                v.push(button(ID_MIC_BTN, "Open Microphone settings", BtnStyle::Primary, true));
            }
        }

        v.push(group(s.pane));
        let badge = match s.control {
            Control::Full => ("Allowed", Tone::Ok),
            Control::ChosenAppsOnly => ("Some apps only", Tone::Warn),
            Control::None => ("Not allowed", Tone::Err),
        };
        v.push(row(ID_CONTROL, Icon::Keyboard, "Hotkey and pasting", "Works in the app you are using", badge));
        if s.control != Control::Full {
            v.push(Item::Text(match s.control {
                Control::ChosenAppsOnly => "OpenTalk may control only the apps you chose, so the hotkey and pasting fail in all others.\n1. Select OpenTalk in the list.\n2. Choose Override System Protections for all apps and confirm.".into(),
                _ if s.by_hand => format!("1. Open Privacy & Security > {}.\n2. Click + and add OpenTalk.\n3. Choose Override System Protections, not Choose Apps, and confirm.", s.pane),
                _ => format!("1. Press Allow, then Open System Settings.\n2. Turn on OpenTalk under Privacy & Security > {}.", s.pane),
            }));
            let label = if s.by_hand || s.control == Control::ChosenAppsOnly { "Open System Settings" } else { "Allow" };
            v.push(button(ID_CONTROL_BTN, label, BtnStyle::Primary, true));
            v.push(note("This page updates by itself; a change can take 15 seconds to count."));
            v.push(note("Allowed it before? macOS can forget that after an update. Remove OpenTalk from the list with the \u{2212} button, then add it again."));
        }
        v
    }

    fn event(&mut self, id: ItemId, ev: Event, cx: &mut Cx) -> Vec<Effect> {
        if !matches!(ev, Event::Pressed | Event::Activated) {
            return Vec::new();
        }
        if id == ID_SPEECH_BTN {
            return vec![Effect::Navigate(Route::Settings(Section::SpeechToText))];
        }
        self.now = (self.api.read)();
        match (id, self.now.mic, self.now.control) {
            (ID_MIC | ID_MIC_BTN, Mic::NotAsked, _) => (self.api.ask_mic)(cx.waker.clone()),
            (ID_MIC | ID_MIC_BTN, Mic::Denied, _) => (self.api.open_mic)(),
            (ID_CONTROL | ID_CONTROL_BTN, _, Control::None) => (self.api.ask_control)(),
            (ID_CONTROL | ID_CONTROL_BTN, _, Control::ChosenAppsOnly) => (self.api.open_control)(),
            _ => {}
        }
        Vec::new()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::core::config::Config;
    use crate::daemon::tray::page::settings::kit::dump;
    use std::cell::{Cell, RefCell};

    thread_local! {
        static NOW: Cell<Status> = const { Cell::new(READY) };
        static CALLS: RefCell<Vec<&'static str>> = const { RefCell::new(Vec::new()) };
    }

    const READY: Status = Status { mic: Mic::Granted, control: Control::Full, pane: "Accessibility", by_hand: false };
    const PANE_27_3: &str = "System & App Protection Override";

    const FAKE: Api = Api {
        speech: |cfg| !cfg.stt.custom_base_url.is_empty(),
        read: || NOW.get(),
        ask_mic: |wake| {
            CALLS.with_borrow_mut(|c| c.push("ask mic"));
            NOW.set(Status { mic: Mic::Granted, ..NOW.get() });
            wake();
        },
        open_mic: || CALLS.with_borrow_mut(|c| c.push("open mic")),
        ask_control: || CALLS.with_borrow_mut(|c| c.push("ask control")),
        open_control: || CALLS.with_borrow_mut(|c| c.push("open control")),
    };

    fn page(s: Status) -> SetupPage {
        NOW.set(s);
        CALLS.take();
        SetupPage { api: FAKE, now: s, speech: true }
    }

    fn text(p: &SetupPage) -> String {
        let mut cfg = Config::default();
        dump(&p.title(), &p.items(&Cx::new(&mut cfg, 0)))
    }

    #[test]
    fn a_new_mac_gets_both_buttons_and_the_steps_of_its_version() {
        let t = text(&page(Status { mic: Mic::NotAsked, control: Control::None, ..READY }));
        assert!(t.contains("row #1 Microphone [Not asked yet:warn]") && t.contains("#2 Allow microphone"), "{t}");
        assert!(t.contains("## Accessibility") && t.contains("[Not allowed:error]") && t.contains("#4 Allow <Primary>"), "{t}");
        assert!(t.contains("Turn on OpenTalk under Privacy & Security > Accessibility."), "{t}");
        assert!(!t.contains("Override"), "{t}");

        let t = text(&page(Status { control: Control::None, pane: PANE_27_3, by_hand: true, ..READY }));
        assert!(t.contains("Click + and add OpenTalk") && t.contains("Choose Override System Protections, not Choose Apps"), "{t}");
        assert!(t.contains("#4 Open System Settings") && t.contains("Allowed it before?"), "{t}");
        assert!(!t.contains("Allow microphone"), "{t}");
    }

    #[test]
    fn a_grant_for_some_apps_only_is_explained() {
        let t = text(&page(Status { control: Control::ChosenAppsOnly, pane: PANE_27_3, by_hand: true, ..READY }));
        assert!(t.contains("[Some apps only:warn]") && t.contains("fail in all others") && t.contains("for all apps"), "{t}");
    }

    #[test]
    fn with_everything_allowed_no_button_is_left() {
        let t = text(&page(READY));
        assert!(t.contains("banner[ok]: OpenTalk is ready.") && !t.contains("button"), "{t}");
    }

    #[test]
    fn with_speech_to_text_missing_it_leads_there_instead_of_calling_itself_ready() {
        let mut cfg = Config::default();
        let mut p = page(READY);
        p.enter(&mut Cx::new(&mut cfg, 0));
        let t = text(&p);
        assert!(!t.contains("is ready") && t.contains("#5 Set up speech-to-text"), "{t}");
        let to = p.event(ID_SPEECH_BTN, Event::Pressed, &mut Cx::new(&mut cfg, 0));
        assert_eq!(to, [Effect::Navigate(Route::Settings(Section::SpeechToText))]);
    }

    #[test]
    fn each_button_asks_macos_or_opens_the_pane() {
        let mut cfg = Config::default();
        let mut cx = Cx::new(&mut cfg, 0);
        let mut run = |s: Status, id: ItemId| {
            let mut p = page(s);
            assert!(p.event(id, Event::Pressed, &mut cx).is_empty());
            CALLS.take()
        };
        assert_eq!(run(Status { mic: Mic::NotAsked, ..READY }, ID_MIC_BTN), ["ask mic"]);
        assert_eq!(run(Status { mic: Mic::Denied, ..READY }, ID_MIC_BTN), ["open mic"]);
        assert_eq!(run(Status { control: Control::None, ..READY }, ID_CONTROL_BTN), ["ask control"]);
        assert_eq!(run(Status { control: Control::ChosenAppsOnly, ..READY }, ID_CONTROL_BTN), ["open control"]);
        assert!(run(READY, ID_CONTROL).is_empty() && run(READY, ID_MIC).is_empty(), "nothing to ask for");
    }

    #[test]
    fn a_wake_shows_a_permission_granted_meanwhile() {
        let mut p = page(Status { mic: Mic::Denied, ..READY });
        assert!(text(&p).contains("Not allowed"));
        NOW.set(READY);
        let mut cfg = Config::default();
        cfg.stt.custom_base_url = "http://127.0.0.1:1".into();
        p.wake(&mut Cx::new(&mut cfg, 0));
        assert!(text(&p).contains("OpenTalk is ready."));
    }
}
