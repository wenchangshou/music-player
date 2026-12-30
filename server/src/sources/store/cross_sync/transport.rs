use super::*;

fn offline() -> ApiError {
    ApiError::new(502, "暂时无法连接云端，恢复后将自动重试")
}

pub(super) fn send(origin: &str, secret: &str, user: &str, mut body: Value) -> ApiResult<Value> {
    if origin != cloud_origin()? {
        return util::fail(409, "云端地址已变化，请先恢复原配置或重新绑定");
    }
    body["protocol"] = json!(1);
    body["username"] = json!(user);
    let client = reqwest::blocking::Client::builder()
        .redirect(reqwest::redirect::Policy::none())
        .connect_timeout(Duration::from_secs(4))
        .timeout(Duration::from_secs(15))
        .build()
        .map_err(|_| offline())?;
    let resp = client
        .post(format!("{origin}/device/personal-sync"))
        .bearer_auth(secret)
        .json(&body)
        .send()
        .map_err(|_| offline())?;
    match resp.status().as_u16() {
        200 => {}
        401 if body["action"] == "claim" => return Err(invalid_code()),
        401 => return Err(not_linked()),
        400 | 409 if body["action"] == "claim" => return Err(invalid_code()),
        403 => return util::fail(403, "云端账号不可用或没有曲库权限"),
        404 | 405 => return util::fail(409, "请先将云端服务器升级至 0.8.6 或更高版本"),
        409 => return util::fail(409, "云端正在同步，请稍后重试"),
        _ => return Err(offline()),
    }
    let mut bytes = Vec::new();
    resp.take(4 * 1024 * 1024 + 1)
        .read_to_end(&mut bytes)
        .map_err(|_| offline())?;
    if bytes.len() > 4 * 1024 * 1024 {
        return Err(offline());
    }
    serde_json::from_slice(&bytes).map_err(|_| offline())
}

impl Store {
    pub(super) fn flush_revocations(&self, user: Option<&str>) {
        let read = || -> rusqlite::Result<Vec<(String, String, String)>> {
            let db = self.read_db();
            let mut q = db.prepare(
                "SELECT username,secret,origin FROM ps_revoke WHERE (?1 IS NULL OR username=?1) ORDER BY rowid LIMIT 8",
            )?;
            let rows = q.query_map([user], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))?;
            rows.collect()
        };
        for (name, secret, origin) in read().unwrap_or_default() {
            let result = send(&origin, &secret, &name, json!({"action":"unlink"}));
            if result.is_ok() || result.is_err_and(|e| e.status == 401) {
                let _ = self.db().execute("DELETE FROM ps_revoke WHERE secret=?", [secret]);
            }
        }
    }
    pub(super) fn sync_home(&self, auth: &Auth, user: &str, pages: usize) -> ApiResult<()> {
        for _ in 0..pages {
            need_permission(auth, user)?;
            let link = Link::get(&self.read_db(), user)?
                .filter(|l| l.home)
                .ok_or_else(|| ApiError::bad("请在已绑定的 Home 端发起同步"))?;
            let sent = self.outgoing(user, &link, features::share(auth, user))?;
            let more = sent.page.more;
            let sent_cursor = sent.page.cursor;
            let response = send(
                &link.origin,
                &link.secret,
                user,
                json!({"action":"exchange","after":link.received,"data":sent}),
            );
            let mut data: Exchange = match response {
                Ok(value) => serde_json::from_value(value["data"].clone()).map_err(|_| offline())?,
                Err(err) if err.status == 401 => {
                    let mut db = self.db();
                    let tx = db.transaction()?;
                    detach(&tx, user)?;
                    tx.execute("DELETE FROM ps_revoke WHERE secret=?", [link.secret])?;
                    tx.commit()?;
                    return util::fail(409, "云端已解除绑定，请重新绑定");
                }
                Err(err) => {
                    self.db().execute(
                        "UPDATE ps_links SET error=? WHERE username=? AND secret=?",
                        params![err.message, user, link.secret],
                    )?;
                    return Ok(());
                }
            };
            need_permission(auth, user)?;
            data.restrict_features(auth, user);
            if !data.valid_feature_ack(&sent) {
                return Err(offline());
            }
            let remote_more = data.page.more;
            let local = self.exchange(user, &link, data, sent_cursor)?;
            if !more && !remote_more && !local.page.more {
                break;
            }
        }
        Ok(())
    }

    pub fn start_personal_sync(self: &Arc<Self>, auth: &Arc<Auth>) {
        let weak = Arc::downgrade(self);
        let weak_auth = Arc::downgrade(auth);
        std::thread::Builder::new()
            .name("personal-sync".into())
            .spawn(move || {
                std::thread::sleep(Duration::from_secs(4));
                loop {
                    {
                        let (Some(store), Some(auth)) = (weak.upgrade(), weak_auth.upgrade()) else {
                            break;
                        };
                        let users = || -> rusqlite::Result<Vec<String>> {
                            let db = store.read_db();
                            let mut st = db.prepare("SELECT username FROM ps_links WHERE home=1")?;
                            let rows = st.query_map([], |r| r.get(0))?;
                            rows.collect()
                        };
                        for user in users().unwrap_or_default() {
                            let _ = store.exclusive(&user, || store.sync_home(&auth, &user, 12));
                        }
                        store.flush_revocations(None);
                    }
                    std::thread::sleep(Duration::from_secs(20));
                }
            })
            .expect("personal sync worker");
    }
}
