//! Admin-only, bounded background physical inventory job.
//! The public start operation accepts a source id only, never a path.

use crate::classical_physical_manifest::{self, ApprovedRoot};
use crate::sources::store::SourceRaw;
use crate::sources::Store;
use crate::util::{ApiError, ApiResult};
use parking_lot::Mutex;
use serde_json::{json, Value};
use std::collections::HashMap;
use std::sync::{Arc, OnceLock, atomic::{AtomicBool, Ordering}};

const MAX_PAGE_BYTES: usize = 128 * 1024;
const MAX_PAGE_ITEMS: usize = 100;

struct Job {
    status: &'static str,
    result: Option<Value>,
    error: Option<String>,
    cancel: Arc<AtomicBool>,
}
#[derive(Default)]
struct Jobs { active: Option<String>, by_source: HashMap<String, Job> }
static JOBS: OnceLock<Mutex<Jobs>> = OnceLock::new();
fn jobs() -> &'static Mutex<Jobs> { JOBS.get_or_init(|| Mutex::new(Jobs::default())) }

fn allowed_source(source: &SourceRaw) -> ApiResult<ApprovedRoot> {
    if !source.enabled || source.kind != "local" || source.library_type != "classical" {
        return Err(ApiError::bad("只能盘点启用的本地古典音源"));
    }
    let path = source.config.get("path").and_then(Value::as_str).unwrap_or("");
    ApprovedRoot::from_exact_path(path).ok_or_else(|| ApiError::bad("音源路径不在本次授权的三个目录内"))
}

/// List only the three explicitly approved, enabled local classical sources.
/// Source configuration is inspected in the database; no source is traversed.
pub fn sources(store: &Store) -> Value {
    let sources: Vec<Value> = store.list_sources(true).into_iter().filter_map(|source| {
        let path = source.get("config")?.get("path")?.as_str()?;
        if source.get("enabled")?.as_bool()? && source.get("kind")?.as_str()? == "local"
            && source.get("libraryType")?.as_str()? == "classical"
            && ApprovedRoot::from_exact_path(path).is_some() {
            Some(json!({"id":source.get("id")?,"name":source.get("name")?,"path":path}))
        } else { None }
    }).collect();
    json!({"sources":sources})
}

fn source_id<'a>(body: &'a Value, allowed_keys: &[&str]) -> ApiResult<&'a str> {
    let object=body.as_object().ok_or_else(||ApiError::bad("请求必须是对象"))?;
    if object.keys().any(|key| !allowed_keys.contains(&key.as_str())) {
        return Err(ApiError::bad("请求包含不支持的字段"));
    }
    let id=object.get("sourceId").and_then(Value::as_str).filter(|s|!s.is_empty() && s.len()<=128)
        .ok_or_else(||ApiError::bad("必须指定有效的 sourceId"))?;
    Ok(id)
}

pub fn start(store: &Store, body: &Value) -> ApiResult<Value> {
    let id=source_id(body,&["action","sourceId"])?;
    let source=store.get_source_raw(id).ok_or_else(||ApiError::not_found("音源不存在"))?;
    let root=allowed_source(&source)?;
    let mut registry=jobs().lock();
    if registry.active.is_some() {
        return Err(ApiError::new(409,"已有物理清单任务进行中"));
    }
    if registry.by_source.len() >= 3 && !registry.by_source.contains_key(id) {
        return Err(ApiError::new(409,"已保存三个音源的盘点结果，无法新增任务"));
    }
    let sid=id.to_owned();
    let cancel=Arc::new(AtomicBool::new(false));
    let old=registry.by_source.insert(sid.clone(), Job{status:"running",result:None,error:None,cancel:cancel.clone()});
    registry.active=Some(sid.clone());
    let thread_sid=sid.clone();
    let spawn=std::thread::Builder::new().name("classical-physical-inventory".into()).spawn(move || {
        let outcome=std::panic::catch_unwind(||classical_physical_manifest::scan_approved_cancellable(root,false,cancel.clone()));
        let mut registry=jobs().lock();
        if let Some(current)=registry.by_source.get_mut(&thread_sid).filter(|current| matches!(current.status,"running"|"cancelling")) {
            match outcome {
                Ok(Ok(mut result))=>{
                    let cancelled=cancel.load(Ordering::Relaxed);
                    current.status=if cancelled{"cancelled"}else{"complete"};
                    if cancelled { result["complete"]=json!(false); }
                    current.result=Some(result);
                },
                Ok(Err(error))=>{current.status="failed";current.error=Some(format!("无法安全盘点：{error}"));},
                Err(_)=>{current.status="failed";current.error=Some("盘点线程异常终止".into());},
            }
        }
        if registry.active.as_deref()==Some(thread_sid.as_str()) { registry.active=None; }
    });
    if let Err(error)=spawn {
        registry.active=None;
        if let Some(old)=old { registry.by_source.insert(sid,old); } else { registry.by_source.remove(&sid); }
        return Err(ApiError::internal(format!("无法启动盘点：{error}")));
    }
    Ok(json!({"sourceId":id,"status":"running","readOnly":true}))
}

pub fn cancel(body: &Value) -> ApiResult<Value> {
    let id=source_id(body,&["action","sourceId"])?;
    let mut registry=jobs().lock();
    let current=registry.by_source.get_mut(id).ok_or_else(||ApiError::not_found("未找到该音源的盘点任务"))?;
    if current.status=="running" {
        current.cancel.store(true,Ordering::Relaxed);
        current.status="cancelling";
    }
    Ok(json!({"sourceId":id,"status":current.status,"readOnly":true}))
}

fn page_result(result: &Value, body: &Value) -> ApiResult<Value> {
    let collection=body.get("collection").and_then(Value::as_str).unwrap_or("summary");
    if !["summary","files","directories","errors"].contains(&collection) {return Err(ApiError::bad("未知清单类型"));}
    let offset=match body.get("offset") { None=>0, Some(v)=>v.as_u64().and_then(|x|usize::try_from(x).ok()).ok_or_else(||ApiError::bad("offset 必须是非负整数"))? };
    let limit=match body.get("limit") {None=>50,Some(v)=>v.as_u64().and_then(|x|usize::try_from(x).ok()).filter(|n|*n>0 && *n<=MAX_PAGE_ITEMS).ok_or_else(||ApiError::bad("limit 必须为 1 至 100"))?};
    let arr=|key: &str|result.get(key).and_then(Value::as_array).ok_or_else(||ApiError::internal("清单结果结构无效"));
    let files=arr("files")?; let dirs=arr("directories")?; let errors=arr("errors")?;
    let summary=json!({"complete":result["complete"],"fileCount":files.len(),"directoryCount":dirs.len(),"errorCount":errors.len(),"hashCalculated":false,"readOnly":true,
        "scope":"physical paths, not inferred recordings; CUE and sidecars included", "identityNote":result["identityNote"]});
    if collection=="summary" {return Ok(json!({"summary":summary,"collection":"summary"}));}
    let values=match collection {"files"=>files,"directories"=>dirs,_=>errors};
    let mut page=Vec::new(); let mut size=0usize;
    for value in values.iter().skip(offset).take(limit) {
        let item_size=serde_json::to_vec(value).map_err(|e|ApiError::internal(e.to_string()))?.len()+1;
        if item_size>MAX_PAGE_BYTES {return Err(ApiError::internal("清单单项过大，无法分页返回"));}
        if size+item_size>MAX_PAGE_BYTES {break;}
        size+=item_size; page.push(value.clone());
    }
    let next=offset.saturating_add(page.len());
    Ok(json!({"summary":summary,"collection":collection,"items":page,"offset":offset,"total":values.len(),"nextOffset":if next<values.len(){Some(next)}else{None}}))
}

pub fn status(body: &Value) -> ApiResult<Value> {
    let id=source_id(body,&["action","sourceId","collection","offset","limit"])?;
    let registry=jobs().lock();
    let current=registry.by_source.get(id).ok_or_else(||ApiError::not_found("未找到该音源的盘点任务"))?;
    match current.status {
        "running"|"cancelling"=>Ok(json!({"sourceId":id,"status":current.status,"readOnly":true})),
        "failed"=>Ok(json!({"sourceId":id,"status":"failed","error":current.error,"readOnly":true})),
        _=>{
            let mut page=page_result(current.result.as_ref().ok_or_else(||ApiError::internal("清单结果缺失"))?,body)?;
            page["sourceId"]=json!(id); page["status"]=json!(current.status); Ok(page)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn src(path:&str)->SourceRaw {SourceRaw{id:"s".into(),name:"n".into(),kind:"local".into(),library_type:"classical".into(),rate_limited:false,enabled:true,config:json!({"path":path})}}
    #[test] fn restricts_source_and_input() {
        assert!(allowed_source(&src("/music/music/Classical")).is_ok());
        assert!(allowed_source(&src("/music/music/索尼精选/古典")).is_ok());
        assert!(allowed_source(&src("/music/music/Classical3")).is_ok());
        for p in ["/music/music/Classical/", "/music/music/Standard 2", "/music/music/Classical/../Classical3"] {assert!(allowed_source(&src(p)).is_err());}
        let mut s=src("/music/music/Classical");s.kind="webdav".into();assert!(allowed_source(&s).is_err());s.kind="local".into();s.enabled=false;assert!(allowed_source(&s).is_err());s.enabled=true;s.library_type="standard".into();assert!(allowed_source(&s).is_err());
        assert!(source_id(&json!({"sourceId":"s","path":"/tmp"}), &["sourceId"]).is_err());
    }
    #[test] fn source_list_includes_only_authorized_enabled_local_classical() {
        let tmp=tempfile::tempdir().unwrap();
        let store=Store::open(&tmp.path().join("data")).unwrap();
        {
            let db=store.db();
            for (id, kind, library, enabled, path) in [
                ("ok", "local", "classical", 1, "/music/music/Classical"),
                ("outside", "local", "classical", 1, "/music/music/Other"),
                ("remote", "webdav", "classical", 1, "/music/music/Classical"),
                ("disabled", "local", "classical", 0, "/music/music/Classical"),
                ("standard", "local", "standard", 1, "/music/music/Classical"),
            ] {
                db.execute("INSERT INTO sources(id,name,kind,library_type,enabled,config_json) VALUES(?1,?1,?2,?3,?4,?5)",
                    rusqlite::params![id,kind,library,enabled,json!({"path":path}).to_string()]).unwrap();
            }
        }
        let list=sources(&store);
        assert_eq!(list["sources"].as_array().unwrap().len(),1);
        assert_eq!(list["sources"][0]["id"],"ok");
    }
    #[test] fn pages_are_bounded_and_report_incomplete() {
        let r=json!({"complete":false,"identityNote":"test","files":[{"path":"a"},{"path":"b"}],"directories":[""],"errors":[{"path":"x"}]});
        let p=page_result(&r,&json!({"collection":"files","limit":1})).unwrap();assert_eq!(p["items"].as_array().unwrap().len(),1);assert_eq!(p["nextOffset"],1);assert_eq!(p["summary"]["complete"],false);
        assert!(page_result(&r,&json!({"collection":"files","limit":101})).is_err());assert!(page_result(&r,&json!({"collection":"../x"})).is_err());
        let big=json!({"complete":true,"identityNote":"test","files":[{"path":"x".repeat(MAX_PAGE_BYTES)}],"directories":[],"errors":[]});assert!(page_result(&big,&json!({"collection":"files"})).is_err());
    }
    #[test] fn completed_sources_remain_separate_and_running_job_can_be_cancelled() {
        let result = |file: &str| json!({"complete":true,"identityNote":"test","files":[{"path":file}],"directories":[],"errors":[]});
        let first=Arc::new(AtomicBool::new(false));
        let second=Arc::new(AtomicBool::new(false));
        {
            let mut registry=jobs().lock();
            registry.by_source.clear();
            registry.by_source.insert("one".into(),Job{status:"complete",result:Some(result("one.flac")),error:None,cancel:first});
            registry.by_source.insert("two".into(),Job{status:"complete",result:Some(result("two.flac")),error:None,cancel:second});
        }
        let one=status(&json!({"sourceId":"one","collection":"files"})).unwrap();
        let two=status(&json!({"sourceId":"two","collection":"files"})).unwrap();
        assert_eq!(one["items"][0]["path"],"one.flac");
        assert_eq!(two["items"][0]["path"],"two.flac");
        let flag=Arc::new(AtomicBool::new(false));
        {
            let mut registry=jobs().lock();
            registry.active=Some("three".into());
            registry.by_source.insert("three".into(),Job{status:"running",result:None,error:None,cancel:flag.clone()});
        }
        assert_eq!(cancel(&json!({"sourceId":"three"})).unwrap()["status"],"cancelling");
        assert!(flag.load(Ordering::Relaxed));
        assert_eq!(status(&json!({"sourceId":"three"})).unwrap()["status"],"cancelling");
        let mut registry=jobs().lock();
        *registry=Jobs::default();
    }
}
