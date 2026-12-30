//! Window layout: sidebar | (top bar / page) | optional queue, with the player bar along the bottom.

pub mod pages;
pub mod player_bar;
pub mod queue;
pub mod sidebar;
pub mod topbar;
pub mod widgets;

use eframe::egui::{self, Align2, Color32, RichText};

use crate::app::{Action, App, UiState};
use crate::route::Route;
use crate::theme;

pub fn render(ctx: &egui::Context, app: &App, st: &mut UiState, acts: &mut Vec<Action>) {
    // Order matters: earlier panels take the outer edges.
    player_bar::show(ctx, app, st, acts);
    sidebar::show(ctx, app, st, acts);
    if st.show_queue {
        queue::show(ctx, app, st, acts);
    }
    topbar::show(ctx, app, st, acts);
    remote_banner(ctx, app, acts);

    egui::CentralPanel::default()
        .frame(egui::Frame::new().fill(theme::BG).inner_margin(egui::Margin { left: 24, right: 16, top: 4, bottom: 0 }))
        .show(ctx, |ui| match app.route.clone() {
            Route::Home => pages::home::show(app, st, ui, acts),
            Route::Search(source, q) => pages::search::show(app, st, ui, acts, source, &q),
            Route::Album(id) => pages::album::show(app, ui, acts, id),
            Route::Artist(id) => pages::artist::show(app, ui, acts, id),
            Route::Playlist(u) => pages::playlist::show(app, ui, acts, &u),
            Route::Library(tab) => pages::library::show(app, st, ui, acts, tab),
            Route::Downloads => pages::downloads::show(app, st, ui, acts),
            Route::Qa => pages::qa::show(app, st, ui, acts),
            Route::Settings => pages::settings::show(app, st, ui, acts),
            Route::Devices => pages::devices::show(app, st, ui, acts),
            Route::RemoteLibrary(tab) => pages::remote_library::show(app, st, ui, acts, tab),
        });

    toast(ctx, app);
}

/// Shown on every page while another device is controlled.
fn remote_banner(ctx: &egui::Context, app: &App, acts: &mut Vec<Action>) {
    let Some(remote) = app.remote_target() else { return };
    let device = remote.target_device();
    let icon = device.map_or("📡", crate::remote::DeviceInfo::icon);
    let name = remote.target_name();
    let library = if remote.target_has_library() { "播放、队列和音乐库" } else { "播放和队列" };
    egui::TopBottomPanel::top("remote_banner")
        .exact_height(38.0)
        .show_separator_line(false)
        .frame(egui::Frame::new().fill(theme::ACCENT.gamma_multiply(0.16)).inner_margin(egui::Margin::symmetric(20, 6)))
        .show(ctx, |ui| {
            ui.horizontal_centered(|ui| {
                ui.label(RichText::new(format!("{icon} 正在遥控 {name}")).strong().color(theme::ACCENT));
                ui.label(RichText::new(format!("· {library}都来自这台设备，操作会在它上面执行")).color(theme::TEXT_WEAK));
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if ui.button("切回本机").clicked() {
                        acts.push(Action::SelectDevice(None));
                    }
                    if remote.state.as_ref().and_then(crate::remote::RemoteState::current).is_some_and(|track| track.tidal_id.is_some())
                        && transfer_button(ui, app, None) {
                        acts.push(Action::TransferHere);
                    }
                });
            });
        });
}

/// Only the native player's TIDAL tracks can be handed to another player or received here.
fn transfer_button(ui: &mut egui::Ui, app: &App, target: Option<&crate::remote::DeviceInfo>) -> bool {
    let (label, name, replaces) = match target {
        Some(device) => ("转移播放", device.name.as_str(), device.has_queue),
        None => ("接到本机", "本机", !app.pb.queue.is_empty()),
    };
    if app.transfer_busy {
        ui.add_enabled(false, egui::Button::new("转移中…"));
        return false;
    }
    if !replaces {
        return ui.button(label).on_hover_text("接续当前 TIDAL 曲目和播放进度").clicked();
    }
    let mut confirmed = false;
    ui.menu_button(label, |ui| {
        ui.label(format!("将替换「{name}」的播放队列并接续进度。"));
        if ui.button("确认转移").clicked() {
            confirmed = true;
            ui.close_menu();
        }
    });
    confirmed
}

fn toast(ctx: &egui::Context, app: &App) {
    let Some((msg, at)) = &app.toast else { return };
    let age = at.elapsed().as_secs_f32();
    if age > 3.5 {
        return;
    }
    let alpha = if age > 3.0 { (3.5 - age) / 0.5 } else { 1.0 };
    egui::Area::new(egui::Id::new("toast"))
        .anchor(Align2::CENTER_BOTTOM, egui::vec2(0.0, -104.0))
        .order(egui::Order::Foreground)
        .interactable(false)
        .show(ctx, |ui| {
            egui::Frame::new()
                .fill(Color32::from_rgb(40, 40, 48).gamma_multiply(alpha))
                .stroke(egui::Stroke::new(1.0, theme::ACCENT.gamma_multiply(0.5 * alpha)))
                .corner_radius(20)
                .inner_margin(egui::Margin::symmetric(18, 9))
                .show(ui, |ui| {
                    ui.label(RichText::new(msg).color(theme::TEXT.gamma_multiply(alpha)));
                });
        });
    if age > 3.0 {
        ctx.request_repaint();
    }
}
