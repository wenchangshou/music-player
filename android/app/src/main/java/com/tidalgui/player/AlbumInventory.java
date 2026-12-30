package com.tidalgui.player;

import android.app.AlertDialog;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import androidx.media3.common.util.UnstableApi;
import org.json.JSONArray;
import org.json.JSONObject;

@UnstableApi
final class AlbumInventory {
    static String diagnosis(String error) {
        String e = error.toLowerCase(java.util.Locale.ROOT);
        if (e.contains("user_blocked") || e.contains("account is blocked")) return "平台报告账号受限";
        if (e.contains("各区账号均仅返回")) return "旧记录，权限或资源原因未明";
        if (e.contains("试听") && e.contains("空地址")) return "仅返回试听片段 / 返回空地址，原因未明";
        if (e.contains("完整性校验失败") || e.contains("音频文件为空或损坏")) return "文件校验未通过";
        if (e.contains("no space left") || e.contains("空间不足")) return "存储空间不足";
        if (e.contains("subscription expired") || e.contains("会员已到期")) return "会员到期";
        if (e.contains("http 401")) return "授权失效";
        if (e.contains("http 403")) return "访问被拒，封禁未确认";
        if (e.contains("http 404")) return "资源未找到";
        if (e.contains("http 429")) return "请求限流";
        if (e.contains("试听")) return "仅返回试听片段";
        if (e.contains("空地址")) return "未返回资源地址";
        if (e.contains("timeout") || e.contains("超时")) return "连接超时";
        return "原因待核实";
    }

    interface Loader { void load(JSONObject album); }

    static String report(JSONObject obj) {
        JSONObject cmp = obj.optJSONObject("comparison");
        return obj.optString("summary") + (cmp == null ? "" : "\n\n逐曲对比\n" + cmp.optString("text"));
    }

    static void detail(MainActivity ui, JSONObject a) {
        if (ui.isDestroyed() || ui.isFinishing()) return;
        String text = a.optString("album") + "\n" + report(a);
        new AlertDialog.Builder(ui).setTitle("专辑核对与逐曲对比").setMessage(text).setNegativeButton("关闭",null)
            .setPositiveButton("复制报告",(d,w)->ui.getSystemService(android.content.ClipboardManager.class)
                .setPrimaryClip(android.content.ClipData.newPlainText("逐曲对比",text))).show();
    }

    static void show(MainActivity ui, JSONArray albums) {
        show(ui, albums, null);
    }

    static void show(MainActivity ui, JSONArray albums, Loader loader) {
        if (ui.isDestroyed() || ui.isFinishing()) return;
        if (albums == null) { ui.toast("请更新目标服务器后再检查"); return; }
        LinearLayout body = ui.column();
        body.setPadding(ui.dp(16),0,ui.dp(16),0);
        EditText search = new EditText(ui);
        search.setHint("搜索专辑、乐章、曲目 ID");
        search.setSingleLine(true);
        body.addView(search);
        android.widget.CheckBox issues = new android.widget.CheckBox(ui);
        issues.setText("仅看缺失或待核实的专辑");
        issues.setChecked(true);
        body.addView(issues);
        ListView list = new ListView(ui);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(ui, android.R.layout.simple_list_item_1);
        list.setAdapter(adapter);
        body.addView(list, new LinearLayout.LayoutParams(-1, ui.dp(310)));
        java.util.List<JSONObject> visible = new java.util.ArrayList<>();
        Runnable filter = () -> {
            visible.clear();
            adapter.clear();
            String q = search.getText().toString().trim().toLowerCase(java.util.Locale.ROOT);
            for (int i=0;i<albums.length();i++) {
                JSONObject a=albums.optJSONObject(i);
                if (a==null || (issues.isChecked() && a.optBoolean("ok"))) continue;
                String name=a.optString("album");
                if (!(name+" "+a.optString("artist")+" "+a.optString("summary")).toLowerCase(java.util.Locale.ROOT).contains(q)) continue;
                adapter.add(name+"\n"+a.optString("line",a.optString("summary").split("\n")[0]));
                visible.add(a);
            }
            if (visible.isEmpty()) adapter.add("当前筛选没有结果");
        };
        search.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s,int start,int count,int after) {}
            public void onTextChanged(CharSequence s,int start,int before,int count) { filter.run(); }
            public void afterTextChanged(android.text.Editable s) {}
        });
        issues.setOnCheckedChangeListener((v,on)->filter.run());
        list.setOnItemClickListener((parent,row,pos,id)->{
            if (pos>=visible.size()) return;
            JSONObject a=visible.get(pos);
            if (loader!=null && !a.has("comparison")) loader.load(a);
            else detail(ui,a);
        });
        filter.run();
        new AlertDialog.Builder(ui).setTitle("逐曲对比 · "+albums.length()+" 张").setView(body).setNegativeButton("关闭",null).show();
    }
}
