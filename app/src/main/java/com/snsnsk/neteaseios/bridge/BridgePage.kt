package com.snsnsk.neteaseios.bridge

import java.util.Locale

/** Pure page renderer executed inside the target game's GMWebviewActivity. */
internal object BridgePage {
    fun render(
        appLabel: String,
        base: String,
        compatibilityMode: Boolean
    ): String {
        // Full recovery and compatibility instructions live in the assistant.
        // The game-side page should only report the current technical stage.
        val guidance = if (compatibilityMode) {
            "兼容请求已提交，尚未确认，请在游戏内核对角色。"
        } else {
            "准备请求已提交，尚未确认，请在游戏内核对角色。"
        }
        val badgeText = escapeHtml("网易 iOS 登录桥接 · $appLabel")

        return buildString {
            append("<!doctype html><html><head><meta charset=\"utf-8\">")
            append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
            append("<style>")
            append("body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;background:#f3f6fc;color:#17263d;font:15px/1.5 -apple-system,BlinkMacSystemFont,sans-serif;padding:16px;box-sizing:border-box}")
            append(".card{max-width:320px;width:100%;background:#fff;border-radius:18px;padding:20px;box-shadow:0 12px 36px rgba(20,33,61,.12);border:1px solid #dbe4f5;box-sizing:border-box}")
            append(".badge{display:inline-block;padding:4px 9px;border-radius:999px;background:#edf3fd;color:#2457a5;font-size:11px;font-weight:600;margin-bottom:10px}")
            append("h2{margin:0 0 9px;font-size:19px;color:#0f172a}")
            append("#status{margin:0 0 16px;color:#475569;font-size:13px;line-height:1.65}")
            append(".warn{margin:0 0 15px;padding:10px 12px;border-radius:10px;background:#fff7ed;border:1px solid #fdba74;color:#9a3412;font-size:12px;line-height:1.6;font-weight:600}")
            append("button{appearance:none;border:0;border-radius:11px;background:#26529b;color:#fff;font-size:14px;font-weight:600;padding:11px 16px;width:100%;cursor:pointer}button:disabled{opacity:.65;cursor:default}")
            append("</style></head><body>")
            append("<div class=\"card\">")
            append("<span class=\"badge\">").append(badgeText).append("</span>")
            append("<h2>准备 iOS 登录</h2>")
            append("<p id=\"status\">正在检测游戏登录状态…</p>")
            append("<div id=\"warn\" class=\"warn\">回游戏后请切换账号重登；若账号弹窗已打开，请先关闭再重开，勿点旧列表。</div>")
            append("<button id=\"returnGame\" disabled onclick=\"window.ntesBridgeClose()\">处理中…</button>")
            append("</div>")
            append("<script>(function(){console.log=function(){};window.ntesBridgeClose=userClose;")
            append("var complete=false,sending=false,tries=0,importing=false,callbackSeen=false,requestPhase='check',returnPending=false,closing=false;")
            append("var base=").append(quote(base)).append(";")
            append("function show(s){document.getElementById('status').textContent=s;}")
            // One close request at a time; a still-visible page can retry a native close.
            append("function lockReturn(){var b=document.getElementById('returnGame');b.disabled=true;b.textContent='正在返回游戏…';}")
            append("function resetReturn(){closing=false;var b=document.getElementById('returnGame');b.disabled=!complete||returnPending;b.textContent=b.disabled?'处理中…':'返回游戏';}")
            append("function closePage(){if(closing)return;closing=true;lockReturn();try{AndroidJSBridge.postMsgToNative(JSON.stringify({methodId:'navigation_bar_func',reqData:{methodId:'close',action:'close'}}));}catch(e){resetReturn();return;}setTimeout(resetReturn,1500);}")
            append("function userClose(){if(!complete||returnPending||closing)return;closePage();}")

            // Based on upstream v1.3.2; keep a timeout even if the game WebView
            // lacks AbortController. Only account/preparation calls get a bounded
            // timeout; waiting for a real MPay SDK callback is handled separately.
            append("function post(route,j,ms){return new Promise(function(resolve,reject){var done=false,ctrl=typeof AbortController==='function'?new AbortController():null;var timer=ms?setTimeout(function(){if(done)return;done=true;if(ctrl)try{ctrl.abort();}catch(e){}reject(Error('timeout'));},ms):0;var opts={method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(j)};if(ctrl)opts.signal=ctrl.signal;fetch(base+route,opts).then(function(r){if(!r.ok)throw Error('http');return r.json();}).then(function(v){if(done)return;done=true;if(timer)clearTimeout(timer);resolve(v);},function(err){if(done)return;done=true;if(timer)clearTimeout(timer);reject(err);});});}")
            append("function fail(reason,text){if(complete)return;complete=true;show(text+' 可通过最近任务打开助手查看详情。');document.getElementById('warn').style.display='none';resetReturn();post('/failed',{reason:reason}).catch(function(){});}")
            // Bound the result report as upstream does; never require a second tap
            // just because the background helper cannot acknowledge the report.
            append("function finishImport(confirmed,reason){if(complete)return;complete=true;returnPending=true;lockReturn();show(confirmed?'准备已确认，请回游戏核对角色。':").append(quote(guidance)).append(");post('/submitted',{confirmed:confirmed,reason:String(reason||'unknown')},1500).then(function(){returnAfterReport();},function(){show('结果未回传助手，请在游戏内核对角色。');returnAfterReport();});function returnAfterReport(){setTimeout(function(){returnPending=false;closePage();},reason==='manual_return'?0:250);}}")
            append("function receiveImport(raw){if(complete||!importing)return;if(!callbackSeen){callbackSeen=true;post('/stage',{event:'sdk_callback_seen'}).catch(function(){});}try{var j=typeof raw==='string'?JSON.parse(raw):raw;if(!j)return;if(j.errCode===0||j.errCode==='0'){finishImport(true,'sdk_confirmed');return;}if(j.errCode!==undefined&&Number(j.errCode)!==0){var m=String(j.errMsg||'');fail(m==='File content is empty'?'sdk_read_failed':m==='No valid login info found'?'sdk_invalid_session':'sdk_rejected','游戏未接受本次准备。');}}catch(e){}}")
            append("function receive(raw){if(complete||sending||importing)return;try{var j=typeof raw==='string'?JSON.parse(raw):raw;if(!j||j.executed_methodId!=='gameContextInfo')return;")
            append("sending=true;requestPhase='check';show('正在检查账号…');var context={full:String(j.user_name||''),game:String(j.game_id||''),channel:String(j.app_channel||'')};post('/check',context,8000).then(function(check){if(complete||!check)return null;if(!check.ok){var r=String(check.reason||'check_failed');fail(r,r==='not_logged_in'?'请返回游戏正常登录，再返回助手查看准备状态。':'游戏账号检查失败，请重新登录后重试。');return null;}requestPhase='prepare';show('正在准备登录…');return post('/prepare',context,12000);}).then(function(v){")
            append("if(complete||!v)return;if(!v.ok||!v.command){var r=String(v.reason||'prepare_failed');fail(r,r==='context_changed'?'游戏账号状态已变化，请重新检测。':'准备未完成。');return;}")
            append("importing=true;var cmd=v.command;cmd.callback={nativeCallback:receiveImport};try{window.postMsgToNative(cmd);post('/stage',{event:'load_dispatched'}).catch(function(){});}catch(e){importing=false;fail('load_not_dispatched','准备未完成，游戏未收到请求。');return;}show('正在等待游戏确认…');setTimeout(function(){if(!complete&&importing)show('仍在等待游戏确认，请勿提前关闭。');},12000);setTimeout(function(){if(!complete&&importing)finishImport(false,callbackSeen?'unrecognized_callback':'callback_timeout');},30000);")
            append("}).catch(function(e){if(complete)return;var timedOut=e&&e.message==='timeout';var reason=timedOut?(requestPhase==='check'?'helper_check_timeout':'helper_prepare_timeout'):'request_failed';fail(reason,timedOut?(requestPhase==='check'?'账号检查通信超时，请检查助手后台运行限制。':'文件准备通信超时，结果未确认，请勿重复操作。'):'操作未完成，请重试。');}).finally(function(){sending=false;});")
            append("raw=null;j=null;}catch(e){fail('invalid_response','游戏响应不兼容。');}}")
            append("function start(){if(complete||sending||importing)return;if(typeof window.postMsgToNative!=='function'||!window.NTCallBackList){if(++tries<30)setTimeout(start,250);else fail('bridge_missing','连接未就绪，请返回游戏正常登录，再返回助手查看准备状态。');return;}")
            append("window.postMsgToNative({methodId:'execute_extend_func',reqData:{methodId:'gameContextInfo',callback_mode:'web'},callback:{nativeCallback:receive}});")
            append("if(++tries<8)setTimeout(start,900);else setTimeout(function(){if(!complete&&!sending&&!importing)fail('no_callback','游戏账号接口暂未响应，可能尚未完成初始化。请返回游戏进入主页，再返回助手。');},1800);}")
            append("window.addEventListener('load',function(){setTimeout(start,700);});})();</script></body></html>")
        }
    }

    private fun escapeHtml(value: String): String = buildString(value.length + 8) {
        for (c in value) {
            when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(c)
            }
        }
    }

    fun quote(value: String): String = buildString(value.length + 8) {
        append('"')
        for (c in value) {
            when {
                c == '"' || c == '\\' -> append('\\').append(c)
                c.code < 32 || c == '<' || c == '>' || c == '&' || c == '\u2028' || c == '\u2029' ->
                    append(String.format(Locale.ROOT, "\\u%04x", c.code))
                else -> append(c)
            }
        }
        append('"')
    }
}
