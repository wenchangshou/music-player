//! A station belongs to one live player session. Network requests can finish
//! after an account change, skip, queue edit or stop. Validate at commit time.
use super::*;

#[derive(Clone, Debug)]
pub(super) struct Station {
    pub id: String,
    pub mode: String,
}

fn valid_token(id: &str) -> bool {
    (1..=64).contains(&id.len()) && id.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
}

fn automatic(t: &Value) -> bool {
    t["recSection"] == "radio" && t.get("radioSession").is_some()
}

impl Engine {
    pub(super) fn radio_queue(&self, body: &Value, skey: &str, username: &str) -> ApiResult<Value> {
        let operation = util::st(body, "operation");
        let id = util::st(body, "radioSession");
        let mode = util::st(body, "mode");
        if !valid_token(&id)
            || !matches!(operation.as_str(), "start" | "replace" | "fill" | "stop")
            || (operation != "stop" && !Store::valid_radio_mode(&mode))
        {
            return util::fail(400, "无效的电台队列操作");
        }
        let raw = util::as_arr(body.get("tracks"));
        if raw.len() > 104
            || (operation == "stop" && !raw.is_empty())
            || (operation != "stop" && !body["tracks"].is_array())
            || (matches!(operation.as_str(), "fill" | "start") && raw.is_empty())
        {
            return util::fail(400, "电台曲目数量不正确");
        }
        let mut tracks = Vec::with_capacity(raw.len());
        let mut ids = HashSet::new();
        for item in raw {
            let tid = util::i(item, "id", 0);
            if tid >= 0 || !ids.insert(tid) {
                return util::fail(400, "电台曲目无效或重复");
            }
            let mut track = self
                .hydrate_track(&json!(tid))
                .ok_or_else(|| ApiError::not_found("曲目已移出曲库，请刷新电台"))?;
            Store::carry_recommendation(item, &mut track);
            if track["recSection"] != "radio" {
                return util::fail(400, "电台批次无效");
            }
            track["radioSession"] = json!(id);
            track["reason"] = json!(util::clip(&util::s(item, "reason"), 192));
            if let Some(group) = item["radioWork"].as_str().filter(|g| valid_token(g)) {
                track["radioWork"] = json!(group);
            }
            tracks.push(track);
        }
        self.with_session(skey, |ps| -> ApiResult<()> {
            if ps.username.is_empty() || !ps.username.eq_ignore_ascii_case(username.trim()) {
                return util::fail(403, "只能操作当前账号的电台");
            }
            if body["revision"].as_i64() != Some(ps.queue_revision)
                || body["expectedIndex"].as_i64() != Some(ps.index)
                || body["expectedTrackId"].as_i64() != Some(ps.current().map(tid_of).unwrap_or(0))
            {
                return util::fail(409, "队列或播放曲目已变化，请刷新后重试");
            }
            if operation != "start"
                && ps
                    .radio
                    .as_ref()
                    .is_none_or(|r| r.id != id || (operation == "fill" && r.mode != mode))
            {
                return util::fail(409, "本次私人电台已结束或已切台");
            }
            let start = operation == "start";
            let current_work = ps.current().and_then(|t| t["radioWork"].as_str()).map(str::to_owned);
            let ahead = (ps.index + 1).max(0) as usize;
            let keep = |t: &Value| {
                operation == "fill"
                    || !automatic(t)
                    || (!start && current_work.is_some() && t["radioWork"].as_str() == current_work.as_deref())
            };
            if ps
                .queue
                .iter()
                .skip(ahead)
                .filter(|t| keep(t))
                .any(|t| ids.contains(&tid_of(t)))
            {
                return util::fail(409, "歌曲已在待播队列中");
            }
            if operation == "fill" && ps.queue.len().saturating_sub(ahead) > 3 {
                return util::fail(409, "队列已有足够的待播曲目");
            }
            if start {
                // Leave the user's upcoming tracks in their original order.
                // The opening work, including every movement, goes first.
                let opening = match tracks[0]["radioWork"].as_str() {
                    None => 1,
                    Some(g) => tracks.iter().take_while(|t| t["radioWork"] == g).count(),
                };
                tracks.splice(opening..opening, ps.queue.drain(ahead..).filter(|t| keep(t)));
                ps.queue = tracks;
                ps.shuffle = false;
                ps.repeat = 0;
                self.select_index(ps, 0, true);
                ps.play_intent = "auto";
            } else {
                let mut i = 0;
                ps.queue.retain(|t| {
                    i += 1;
                    i <= ahead || keep(t)
                });
                ps.queue.extend(tracks);
                // Limit retained old automatic entries in a long-running station.
                // Never trim the current item or pending user requests.
                if ps.index > 240 {
                    let mut n = (ps.index - 180) as usize;
                    let old = ps.queue.len();
                    ps.queue.retain(|t| {
                        if n == 0 {
                            return true;
                        }
                        n -= 1;
                        !automatic(t)
                    });
                    ps.index -= (old - ps.queue.len()) as i64;
                }
            }
            ps.station_stopped = operation == "stop";
            ps.radio = (operation != "stop").then_some(Station { id, mode });
            ps.queue_revision += 1;
            ps.unshuffled = ps.queue.clone();
            self.persist_queue(ps);
            Ok(())
        })?;
        Ok(self.build_state(false, skey, username))
    }
}
