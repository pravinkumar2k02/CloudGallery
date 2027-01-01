//! Screens before the gallery: choosing a source, signing in, unlocking, waiting, problems.

use super::style;
use crate::app::{
    App, AppLockForm, ChatPicker, CredentialsForm, LoginForm, LoginStage, Problem, Screen, SecretKind, UnlockForm,
};
use eframe::egui::{self, RichText};

enum Action {
    EnterPassword(String),
    EraseAndStartOver,
    ChooseTelegram,
    ChooseFolder,
    BackToWelcome,
    SaveCredentials(i32, String),
    SendCode(String),
    SubmitCode(String),
    SubmitPassword(String),
    UseChat(usize),
    Unlock(SecretKind, String, bool),
    Retry,
    DeepScan,
    ChooseAnotherChat,
}

/// A centred column of fixed width.
fn column(ui: &mut egui::Ui, width: f32, add: impl FnOnce(&mut egui::Ui)) {
    egui::CentralPanel::default().show(ui, |ui| {
        ui.vertical_centered(|ui| {
            ui.add_space((ui.available_height() * 0.12).min(90.0));
            egui::Frame::new()
                .fill(style::PANEL)
                .corner_radius(14)
                .inner_margin(28)
                .stroke(egui::Stroke::new(1.0, egui::Color32::from_rgb(0x2a, 0x30, 0x3b)))
                .show(ui, |ui| {
                    ui.set_width(width);
                    ui.with_layout(egui::Layout::top_down(egui::Align::Min), add);
                });
        });
    });
}

fn heading(ui: &mut egui::Ui, text: &str) {
    ui.label(RichText::new(text).size(24.0).strong());
}

fn dim(ui: &mut egui::Ui, text: &str) {
    ui.label(RichText::new(text).color(style::DIM));
}

fn error_line(ui: &mut egui::Ui, error: &Option<String>) {
    if let Some(error) = error {
        ui.colored_label(style::ERROR, error);
    }
}

pub fn draw(app: &mut App, ui: &mut egui::Ui) {
    let mut action = None;
    match &mut app.screen {
        Screen::AppLock(form) => app_lock(ui, form, &mut action),
        Screen::Welcome => welcome(ui, &mut action),
        Screen::Credentials(form) => credentials(ui, form, &mut action),
        Screen::Login(form) => login(ui, form, &mut action),
        Screen::Chats(picker) => chats(ui, picker, &mut action),
        Screen::Busy(busy) => {
            let (title, detail) = (busy.title.clone(), busy.detail.clone());
            let wait = app.telegram_wait_note(ui.ctx());
            column(ui, 460.0, |ui| {
                ui.horizontal(|ui| {
                    ui.spinner();
                    heading(ui, &title);
                });
                dim(ui, &detail);
                if let Some(wait) = &wait {
                    ui.add_space(4.0);
                    ui.colored_label(egui::Color32::from_rgb(0xff, 0xc1, 0x4d), wait);
                }
                ui.add_space(8.0);
                if ui.button("Cancel").clicked() {
                    action = Some(Action::BackToWelcome);
                }
            });
        }
        Screen::Unlock(form) => unlock(ui, form, &mut action),
        Screen::Problem(problem) => problem_screen(ui, problem, &mut action),
        Screen::Gallery => {}
    }
    if let Some(action) = action {
        perform(app, action);
    }
}

fn perform(app: &mut App, action: Action) {
    match action {
        Action::EnterPassword(password) => {
            if let Screen::AppLock(form) = &mut app.screen {
                form.busy = true;
                form.error = None;
            }
            app.enter_password(password);
        }
        Action::EraseAndStartOver => app.erase_and_start_over(),
        Action::ChooseTelegram => app.choose_telegram(),
        Action::ChooseFolder => {
            if let Some(path) = rfd::FileDialog::new().set_title("Choose the folder with the .ptg files").pick_folder() {
                app.choose_folder(path);
            }
        }
        Action::BackToWelcome => app.back_to_welcome(),
        Action::SaveCredentials(id, hash) => app.save_credentials(id, &hash),
        Action::SendCode(phone) => {
            if let Screen::Login(form) = &mut app.screen {
                form.busy = true;
                form.error = None;
            }
            app.request_code(phone);
        }
        Action::SubmitCode(code) => {
            if let Screen::Login(form) = &mut app.screen {
                form.busy = true;
                form.error = None;
            }
            app.submit_code(code);
        }
        Action::SubmitPassword(password) => {
            if let Screen::Login(form) = &mut app.screen {
                form.busy = true;
                form.error = None;
            }
            app.submit_password(password);
        }
        Action::UseChat(index) => {
            if let Screen::Chats(picker) = &app.screen
                && let Some(chat) = picker.chats.get(index).cloned()
            {
                app.choose_chat(&chat);
            }
        }
        Action::Unlock(kind, text, remember) => {
            if let Screen::Unlock(form) = &mut app.screen {
                form.busy = true;
                form.error = None;
            }
            app.try_unlock(kind, text, remember);
        }
        Action::Retry => app.begin_scan(false),
        Action::DeepScan => app.begin_scan(true),
        Action::ChooseAnotherChat => {
            app.settings.chat_id = None;
            app.load_chats();
        }
    }
}

fn app_lock(ui: &mut egui::Ui, form: &mut AppLockForm, action: &mut Option<Action>) {
    column(ui, 440.0, |ui| {
        heading(ui, "🔒 Cloud Gallery is locked");
        if form.forgot {
            ui.label("The password can't be recovered, but you can start over on this PC.");
            dim(ui, "This erases what the program saved here: the Telegram sign-in, the remembered key, the file list, the thumbnails and the password. Your backup and your phone are not touched.");
            dim(ui, "Afterwards, sign in to Telegram again and enter your backup's passphrase or recovery key. Make sure you have it first. The old sign-in stays listed in Telegram under Settings > Devices, where you can end it.");
            error_line(ui, &form.error);
            ui.add_space(6.0);
            ui.horizontal(|ui| {
                if ui.button("Back").clicked() {
                    form.forgot = false;
                    form.error = None;
                }
                if ui.button(RichText::new("Erase and start over").color(style::ERROR)).clicked() {
                    *action = Some(Action::EraseAndStartOver);
                }
            });
            return;
        }
        dim(ui, "Enter the password you set for this program.");
        ui.add_space(6.0);
        let mut submit = false;
        ui.add_enabled_ui(!form.busy, |ui| {
            let edit = ui.add(
                egui::TextEdit::singleline(&mut form.text).password(!form.show).hint_text("password").desired_width(f32::INFINITY),
            );
            submit = edit.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter));
            if !submit && !edit.has_focus() && form.text.is_empty() {
                edit.request_focus();
            }
            ui.checkbox(&mut form.show, "Show what I type");
            submit |= ui.add(style::primary("Open")).clicked();
        });
        if form.busy {
            ui.horizontal(|ui| {
                ui.spinner();
                dim(ui, "Checking…");
            });
        }
        error_line(ui, &form.error);
        if submit && !form.text.is_empty() && !form.busy {
            *action = Some(Action::EnterPassword(form.text.clone()));
        }
        ui.add_space(4.0);
        if !form.busy && ui.link("Forgot password?").clicked() {
            form.forgot = true;
            form.error = None;
        }
    });
}

fn welcome(ui: &mut egui::Ui, action: &mut Option<Action>) {
    column(ui, 520.0, |ui| {
        ui.label(RichText::new("Cloud Gallery").size(34.0).strong());
        ui.label(RichText::new("for Windows").size(16.0).color(style::ACCENT));
        ui.add_space(10.0);
        dim(ui, "See the photos and videos your phone backed up, on this PC. They are decrypted here with your passphrase or recovery key; nothing is written to disk unless you save a copy, and nothing is uploaded unless you add files yourself.");
        ui.add_space(16.0);
        if ui.add_sized([ui.available_width(), 44.0], style::primary("Open from Telegram")).clicked() {
            *action = Some(Action::ChooseTelegram);
        }
        dim(ui, "Reads the chat the phone app backs up to (Saved Messages or your private channel).");
        ui.add_space(8.0);
        if ui.add_sized([ui.available_width(), 40.0], egui::Button::new("Open a folder of .ptg files")).clicked() {
            *action = Some(Action::ChooseFolder);
        }
        dim(ui, "For a copy of the backup you saved on a disk.");
    });
}

fn credentials(ui: &mut egui::Ui, form: &mut CredentialsForm, action: &mut Option<Action>) {
    column(ui, 560.0, |ui| {
        heading(ui, "Your Telegram app credentials");
        dim(ui, "Telegram requires every program that signs in to have its own api_id and api_hash. They are free and belong to you, not to this program. Use the same pair you gave the phone app.");
        ui.add_space(6.0);
        ui.label("1. Open my.telegram.org and sign in with your phone number.");
        ui.label("2. Choose “API development tools” and create an application (any name).");
        ui.label("3. Copy the two values here.");
        if ui.link("Open my.telegram.org").clicked() {
            crate::util::open_web_page("https://my.telegram.org/apps");
        }
        ui.add_space(8.0);
        egui::Grid::new("credentials").num_columns(2).spacing([12.0, 10.0]).show(ui, |ui| {
            ui.label("api_id");
            ui.add(egui::TextEdit::singleline(&mut form.api_id).hint_text("digits only").desired_width(300.0));
            ui.end_row();
            ui.label("api_hash");
            ui.add(egui::TextEdit::singleline(&mut form.api_hash).password(true).hint_text("32 letters and digits").desired_width(300.0));
            ui.end_row();
        });
        error_line(ui, &form.error);
        ui.add_space(6.0);
        ui.horizontal(|ui| {
            if ui.button("Back").clicked() {
                *action = Some(Action::BackToWelcome);
            }
            if ui.add(style::primary("Continue")).clicked() {
                match (form.api_id.trim().parse::<i32>(), form.api_hash.trim()) {
                    (Ok(id), hash) if id > 0 && hash.len() >= 16 && hash.bytes().all(|b| b.is_ascii_alphanumeric()) => {
                        *action = Some(Action::SaveCredentials(id, hash.to_owned()));
                    }
                    _ => form.error = Some("The api_id is a number and the api_hash is 32 letters and digits.".into()),
                }
            }
        });
        dim(ui, "Stored on this PC, protected by your Windows account.");
    });
}

fn login(ui: &mut egui::Ui, form: &mut LoginForm, action: &mut Option<Action>) {
    column(ui, 460.0, |ui| {
        heading(ui, "Sign in to Telegram");
        dim(ui, "This is the same sign-in as Telegram on another device. The session stays on this PC, protected by your Windows account. Cloud Gallery reads your backup chat, and posts to it only when you add pictures or videos yourself.");
        ui.add_space(6.0);
        let enabled = !form.busy;
        ui.add_enabled_ui(enabled, |ui| match form.stage.clone() {
            LoginStage::Phone => {
                ui.label("Phone number, with country code");
                let edit = ui.add(egui::TextEdit::singleline(&mut form.phone).hint_text("+91 98765 43210").desired_width(280.0));
                let submit = ui.add(style::primary("Send code")).clicked()
                    || (edit.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter)));
                if submit && form.phone.trim().len() > 6 {
                    *action = Some(Action::SendCode(form.phone.clone()));
                }
            }
            LoginStage::Code => {
                ui.label("The code Telegram just sent to your other devices");
                let edit = ui.add(egui::TextEdit::singleline(&mut form.code).hint_text("12345").desired_width(160.0));
                edit.request_focus();
                let submit = ui.add(style::primary("Sign in")).clicked()
                    || (edit.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter)));
                if submit && !form.code.trim().is_empty() {
                    *action = Some(Action::SubmitCode(form.code.clone()));
                }
            }
            LoginStage::Password(hint) => {
                ui.label("Your two-step verification password");
                if let Some(hint) = hint.filter(|h| !h.is_empty()) {
                    dim(ui, &format!("Hint: {hint}"));
                }
                let edit = ui.add(egui::TextEdit::singleline(&mut form.password).password(true).desired_width(280.0));
                let submit = ui.add(style::primary("Continue")).clicked()
                    || (edit.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter)));
                if submit && !form.password.is_empty() {
                    *action = Some(Action::SubmitPassword(form.password.clone()));
                }
            }
        });
        if form.busy {
            ui.horizontal(|ui| {
                ui.spinner();
                dim(ui, "Talking to Telegram…");
            });
        }
        error_line(ui, &form.error);
        ui.add_space(6.0);
        if ui.button("Back").clicked() {
            *action = Some(Action::BackToWelcome);
        }
    });
}

fn chats(ui: &mut egui::Ui, picker: &mut ChatPicker, action: &mut Option<Action>) {
    column(ui, 520.0, |ui| {
        heading(ui, "Where is your backup?");
        dim(ui, "Choose the chat the phone app backs up to. Most people use Saved Messages.");
        ui.add_space(6.0);
        egui::ScrollArea::vertical().max_height(320.0).show(ui, |ui| {
            for (index, chat) in picker.chats.iter().enumerate() {
                let label = match chat.kind {
                    ptg_telegram::ChatKind::SavedMessages => format!("★  {}", chat.title),
                    ptg_telegram::ChatKind::Group => format!("👥  {}", chat.title),
                    ptg_telegram::ChatKind::Channel => format!("📢  {}", chat.title),
                };
                ui.selectable_value(&mut picker.selected, index, label);
            }
        });
        ui.add_space(8.0);
        ui.horizontal(|ui| {
            if ui.button("Back").clicked() {
                *action = Some(Action::BackToWelcome);
            }
            if ui.add(style::primary("Use this chat")).clicked() {
                *action = Some(Action::UseChat(picker.selected));
            }
        });
    });
}

fn unlock(ui: &mut egui::Ui, form: &mut UnlockForm, action: &mut Option<Action>) {
    column(ui, 480.0, |ui| {
        heading(ui, "Unlock your gallery");
        dim(ui, "Use the same passphrase or recovery key you set up on the phone. It is checked on this PC and never sent anywhere.");
        ui.add_space(6.0);
        ui.horizontal(|ui| {
            ui.selectable_value(&mut form.kind, SecretKind::Passphrase, "Passphrase");
            ui.selectable_value(&mut form.kind, SecretKind::RecoveryKey, "Recovery key");
        });
        let hint = match form.kind {
            SecretKind::Passphrase => "your passphrase",
            SecretKind::RecoveryKey => "XXXX-XXXX-XXXX-XXXX-XXXX-XXXX-XXXX-XXXX-XXXX",
        };
        let mut submit = false;
        ui.add_enabled_ui(!form.busy, |ui| {
            let edit = ui.add(
                egui::TextEdit::singleline(&mut form.text)
                    .password(!form.show)
                    .hint_text(hint)
                    .desired_width(f32::INFINITY),
            );
            if !edit.has_focus() && form.text.is_empty() {
                edit.request_focus();
            }
            submit = edit.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter));
            ui.checkbox(&mut form.show, "Show what I type");
            ui.checkbox(&mut form.remember, "Keep this PC unlocked");
            if form.remember {
                ui.label(
                    RichText::new("The key is stored here, protected by your Windows account. Anyone who can sign in as you on this PC could open the gallery. Choose “Lock” in the gallery to forget it.")
                        .small()
                        .color(style::DIM),
                );
            }
            if ui.add(style::primary("Unlock")).clicked() {
                submit = true;
            }
        });
        if form.busy {
            ui.horizontal(|ui| {
                ui.spinner();
                dim(ui, "Checking… this takes a moment on purpose.");
            });
        }
        error_line(ui, &form.error);
        if submit && !form.text.trim().is_empty() && !form.busy {
            *action = Some(Action::Unlock(form.kind, form.text.clone(), form.remember));
        }
        ui.add_space(4.0);
        if ui.button("Choose another backup").clicked() {
            *action = Some(Action::BackToWelcome);
        }
    });
}

fn problem_screen(ui: &mut egui::Ui, problem: &Problem, action: &mut Option<Action>) {
    column(ui, 540.0, |ui| {
        ui.label(RichText::new(&problem.title).size(22.0).strong().color(style::ERROR));
        ui.label(&problem.detail);
        ui.add_space(10.0);
        ui.horizontal_wrapped(|ui| {
            if ui.add(style::primary("Try again")).clicked() {
                *action = Some(Action::Retry);
            }
            if problem.offer_deep_scan && ui.button("Search the whole chat").clicked() {
                *action = Some(Action::DeepScan);
            }
            if problem.offer_deep_scan && ui.button("Choose another chat").clicked() {
                *action = Some(Action::ChooseAnotherChat);
            }
            if ui.button("Choose another source").clicked() {
                *action = Some(Action::BackToWelcome);
            }
        });
    });
}
