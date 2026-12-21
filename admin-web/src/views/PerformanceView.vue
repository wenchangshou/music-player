<template>
  <div>
    <div class="page-header">
      <div><h2>系统性能</h2><p>每 10 秒更新 · {{ updated || '正在获取数据' }}</p></div>
      <n-button secondary :loading="busy" @click="load">立即刷新</n-button>
    </div>
    <n-alert v-if="error" type="warning">{{ error }}</n-alert>
    <template v-if="data">
      <section class="stats">
        <n-card v-for="[label,value,hint] in cards" :key="label" size="small">
          <small>{{ label }}</small><strong>{{ value }}</strong><small>{{ hint }}</small>
        </n-card>
      </section>
      <n-alert v-if="data.disk && data.disk.free < data.disk.reserve" type="warning">
        磁盘可用空间低于保护线。音频缓存回收会跳过已固定的文件，请检查其他磁盘占用。
      </n-alert>
      <n-card title="接口与音源响应时间" size="small">
        <p>每项保留最近 256 次请求。P95 表示 95% 的请求在该时间内完成响应准备。</p>
        <table v-if="rows.length">
          <thead><tr><th>接口或音源</th><th>样本</th><th>P95</th></tr></thead>
          <tbody><tr v-for="row in rows" :key="row.key">
            <td>{{ row.name }}</td><td>{{ row.n }}</td>
            <td><span :style="{width: (100 * row.p95 / maxMs) + '%'}"></span>{{ row.p95 }} ms</td>
          </tr></tbody>
        </table>
        <n-empty v-else description="等待播放、下载或曲库请求" />
        <p>中转首字节记录服务器发出首块数据前的耗时。网盘直连仅包含地址解析和跳转，不含手机到网盘的传输耗时。</p>
      </n-card>
    </template>
  </div>
</template>
<script setup lang="ts">
import { ref, computed, onMounted, onUnmounted } from "vue";
import { NAlert, NButton, NCard, NEmpty } from "naive-ui";
import { getPerformance } from "../api/client";
interface Stats {
  performance: { cpu:number|null; coverHits:number; coverMisses:number; routes:Record<string,{n:number;p95:number}> };
  disk?: {total:number;free:number;reserve:number};
  memory:{rssBytes:number};
  engine:{activeStreams:number;relayOnline:number;audioCache:{bytes:number;maxBytes:number}};
  http:{streamRequests:number;streamDirect302:number;requests5xx:number;requestsTotal:number};
}
const busy=ref(false),error=ref(""),updated=ref(""),data=ref<Stats>();
async function load(){
  if(busy.value || document.hidden) return;
  busy.value=true;
  try {
    const value=await getPerformance<Stats>();
    if(!value.performance) throw new Error("请更新服务端以查看性能信息");
    data.value=value;
    updated.value=new Date().toLocaleTimeString();
    error.value="";
  } catch(e){error.value=e instanceof Error?e.message:"读取性能信息失败";}
  finally{busy.value=false;}
}
let timer:number;
onMounted(()=>{load();timer=window.setInterval(load,10000);});
onUnmounted(()=>window.clearInterval(timer));
const names:Record<string,string>={library:"曲库同步",download:"下载响应",play:"播放响应",firstByte:"中转下载首字节",artwork:"封面",warm:"直连预解析",control:"播放控制与曲库操作"};
const rows=computed(()=>Object.entries(data.value?.performance.routes||{}).map(([key,v])=>({key,name:names[key]||key.replace(/^source:/,"音源 · "),...v})).sort((a,b)=>b.p95-a.p95));
const maxMs=computed(()=>Math.max(1,...rows.value.map(r=>r.p95)));
const gb=(v:number)=>(v/1073741824).toFixed(2)+" GiB";
const rate=(a:number,b:number)=>b?(100*a/b).toFixed(1)+"%":"—";
const cards=computed(()=>{
  if(!data.value)return [];
  const {engine:e,http:h,performance:p,disk:d,memory:m}=data.value;
  return [
    ["主机 CPU",p.cpu==null?"采样中":p.cpu+"%","服务内存 "+Math.round(m.rssBytes/1048576)+" MiB"],
    ["磁盘可用",d?gb(d.free):"—",d?"共 "+gb(d.total)+" · 保护线 "+gb(d.reserve):"无磁盘信息"],
    ["在线设备",String(e.relayOnline),"活跃音频流 "+e.activeStreams],
    ["音频缓存",gb(e.audioCache.bytes),"上限 "+gb(e.audioCache.maxBytes)],
    ["音频直连比例",rate(h.streamDirect302,h.streamRequests),h.streamDirect302+" 次跳转 / "+h.streamRequests+" 次请求"],
    ["缩略图缓存命中率",rate(p.coverHits,p.coverHits+p.coverMisses),p.coverHits+" 次命中 · "+p.coverMisses+" 次未命中"],
    ["服务端错误",String(h.requests5xx),"启动后共 "+h.requestsTotal+" 次请求"]
  ];
});
</script>
<style scoped>
.stats{display:grid;grid-template-columns:repeat(auto-fit,minmax(185px,1fr));gap:12px;margin:16px 0}
strong{display:block;font-size:24px;margin:5px 0}small,p{opacity:.72}table{width:100%;border-collapse:collapse}
th,td{text-align:left;padding:10px 4px;border-bottom:1px solid #8883;overflow-wrap:anywhere}
td:last-child,th:last-child{width:38%;text-align:right;position:relative}
td span{background:#38b99a25;border-radius:4px;position:absolute;left:0;top:20%;height:60%}
</style>
