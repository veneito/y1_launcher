package com.themoon.y1;

import android.content.Context;
import android.net.wifi.WifiManager;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.util.Locale;

public class Y1WebServer extends Thread {
    private ServerSocket serverSocket;
    private volatile boolean running = true;
    private CompanionStatusServer companionStatus;
    private File rootFolder;
    private Context context;

    public Y1WebServer(Context context, File originalRootFolder) {
        this.context = context;
        // Y1: /storage/sdcard0. Y2 with readable SD: /storage (sdcard0 + sdcard1).
        this.rootFolder = StoragePaths.getWebServerRoot();
    }

    public void run() {
        try {
            synchronized (this) {
                if (!running) return;
                serverSocket = new ServerSocket(8080);
                String wifiAddress = getLocalIpAddress();
                if (!"0.0.0.0".equals(wifiAddress) && !"Unknown IP".equals(wifiAddress)) {
                    companionStatus = new CompanionStatusServer(context, rootFolder,
                            InetAddress.getByName(wifiAddress));
                    companionStatus.start();
                }
            }
            try { VerifiedUpload.sweep(rootFolder.getCanonicalFile(), 0); } catch (Exception e) {}
            while (running) {
                Socket socket = serverSocket.accept();
                if (activeConnections.incrementAndGet() > 16) { activeConnections.decrementAndGet(); try { socket.close(); } catch (Exception e) {} continue; }
                new Thread(new RequestHandler(socket)).start();
            }
        } catch (Exception e) {}
    }

    public synchronized void stopServer() {
        running = false;
        if (companionStatus != null) companionStatus.stopServer();
        try { if (serverSocket != null) serverSocket.close(); } catch(Exception e){}
    }

    public String getLocalIpAddress() {
        try {
            WifiManager wm = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
            int ipAddress = wm.getConnectionInfo().getIpAddress();
            return String.format(Locale.US, "%d.%d.%d.%d", (ipAddress & 0xff), (ipAddress >> 8 & 0xff), (ipAddress >> 16 & 0xff), (ipAddress >> 24 & 0xff));
        } catch (Exception ex) { return "Unknown IP"; }
    }

    private final java.util.concurrent.atomic.AtomicInteger activeConnections = new java.util.concurrent.atomic.AtomicInteger();

    // Canonical file under the media root (the root itself allowed), or null if the path escapes it.
    private File resolve(String rel) throws IOException {
        File root = rootFolder.getCanonicalFile();
        File f = new File(root, rel == null ? "" : rel).getCanonicalFile();
        return f.equals(root) || f.getPath().startsWith(root.getPath() + File.separator) ? f : null;
    }

    private static String param(String path, String key) {
        int q = path.indexOf('?');
        if (q < 0) return null;
        for (String p : path.substring(q + 1).split("&")) {
            int eq = p.indexOf('=');
            if (eq > 0 && p.substring(0, eq).equals(key)) {
                try { return URLDecoder.decode(p.substring(eq + 1), "UTF-8"); } catch (Exception e) { return null; }
            }
        }
        return null;
    }

    private static boolean badName(String n) {
        return n == null || n.isEmpty() || n.equals(".") || n.equals("..") || n.indexOf('/') >= 0 || n.indexOf('\\') >= 0;
    }

    private String apiToken() {
        try {
            File f = new File(new File(context.getFilesDir(), "companion-pairing"), "api-token");
            if (!f.isFile() || f.length() > 256) return null;
            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(new FileInputStream(f), "UTF-8"));
            try { String t = r.readLine(); return t == null || t.trim().isEmpty() ? null : t.trim(); } finally { r.close(); }
        } catch (Exception e) { return null; }
    }

    private static String jsonStr(String v) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (c == '"' || c == '\\') sb.append('\\').append(c);
            else if (c < 0x20) sb.append(String.format(Locale.US, "\\u%04x", (int) c));
            else sb.append(c);
        }
        return sb.append('"').toString();
    }

    // Streams {"path","size","mtime"} for every file under dir (paths relative to the media root, '/' separated).
    private static void writeManifest(File dir, int rootLen, OutputStream os, boolean[] first, int depth) throws IOException {
        File[] files = dir.listFiles();
        if (files == null || depth > 8) return;
        for (File f : files) {
            String name = f.getName();
            if (f.isDirectory()) { writeManifest(f, rootLen, os, first, depth + 1); continue; }
            if (name.startsWith(".y1-")) continue;
            String rel = f.getPath().substring(rootLen).replace(File.separatorChar, '/');
            os.write(((first[0] ? "" : ",") + "{\"path\":" + jsonStr(rel) + ",\"size\":" + f.length()
                    + ",\"mtime\":" + (f.lastModified() / 1000) + "}").getBytes("UTF-8"));
            first[0] = false;
        }
    }

    // Discards what is left of a request body (at most 1 GiB; the socket's 30 s read timeout bounds a stalled client).
    private static void drainBody(InputStream in, long total, long alreadyRead) {
        long left = Math.min(total - alreadyRead, 1L << 30);
        byte[] buf = new byte[8192];
        try {
            while (left > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) break;
                left -= n;
            }
        } catch (IOException ignored) {}
    }

    // Bearer header (API clients) or y1t cookie (the browser file manager, so img/audio/download links carry it too).
    private static boolean authorized(String token, String authorization, String cookie) throws IOException {
        if (java.security.MessageDigest.isEqual(("Bearer " + token).getBytes("UTF-8"), String.valueOf(authorization).getBytes("UTF-8"))) return true;
        if (cookie != null) {
            for (String part : cookie.split(";")) {
                part = part.trim();
                if (part.startsWith("y1t=")) {
                    try {
                        return java.security.MessageDigest.isEqual(token.getBytes("UTF-8"), URLDecoder.decode(part.substring(4), "UTF-8").getBytes("UTF-8"));
                    } catch (Exception e) { return false; }
                }
            }
        }
        return false;
    }

    private static String readBody(InputStream in, int len) throws IOException {
        if (len <= 0 || len > 4096) return "";
        byte[] b = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(b, off, len - off);
            if (n < 0) break;
            off += n;
        }
        return new String(b, 0, off, "UTF-8");
    }

    // Errors (4xx/5xx) are JSON {"error":..., "status":...}; successes keep their plain body.
    private static void reply(OutputStream os, int code, String reason, String body) throws IOException {
        if (code >= 400) reply(os, code, reason, "{\"error\":" + jsonStr(body) + ",\"status\":" + code + "}", "application/json; charset=UTF-8");
        else reply(os, code, reason, body, "text/plain; charset=UTF-8");
    }

    private static void reply(OutputStream os, int code, String reason, String body, String type) throws IOException {
        byte[] b = body.getBytes("UTF-8");
        os.write(("HTTP/1.1 " + code + " " + reason + "\r\nContent-Type: " + type + "\r\nContent-Length: " + b.length + "\r\nConnection: close\r\n\r\n").getBytes("UTF-8"));
        os.write(b);
    }

    private static void sendFile(OutputStream os, File f, String extraHeaders) throws IOException {
        os.write(("HTTP/1.1 200 OK\r\n" + extraHeaders + "Content-Length: " + f.length() + "\r\nAccept-Ranges: bytes\r\nConnection: close\r\n\r\n").getBytes("UTF-8"));
        FileInputStream fis = new FileInputStream(f);
        try {
            byte[] buffer = new byte[8192];
            int n;
            while ((n = fis.read(buffer)) != -1) os.write(buffer, 0, n);
        } finally { fis.close(); }
    }

    private void deleteFileOrFolder(File fileOrDirectory) {
        if (fileOrDirectory.isDirectory()) {
            File[] children = fileOrDirectory.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteFileOrFolder(child);
                }
            }
        }
        fileOrDirectory.delete();
    }

    private class RequestHandler implements Runnable {
        private Socket socket;
        public RequestHandler(Socket socket) { this.socket = socket; }

        private String readHeaderLine(InputStream is) throws java.io.IOException {
            StringBuilder sb = new StringBuilder();
            int c;
            while ((c = is.read()) != -1) {
                if (c == '\r') continue;
                if (c == '\n') break;
                if (sb.length() >= 8192) throw new java.io.IOException("Header line too long");
                sb.append((char) c);
            }
            return sb.toString();
        }

        public void run() {
            try {
                // Playback shares this single-core chip: a big upload at normal priority made the audio underrun.
                try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); } catch (Exception ignored) {}
                socket.setSoTimeout(30000);
                InputStream is = socket.getInputStream();
                OutputStream os = socket.getOutputStream();

                String requestLine = readHeaderLine(is);
                if (requestLine == null || requestLine.isEmpty()) return;

                String[] parts = requestLine.split(" ");
                if (parts.length < 2) { reply(os, 400, "Bad Request", "Bad request line"); return; }
                String method = parts[0];
                String path = parts[1];
                String authorization = null;
                String cookie = null;

                int contentLength = 0;
                boolean hasContentLength = false;
                String uploadSha256 = null;
                String line;
                while (!(line = readHeaderLine(is)).isEmpty()) {
                    if (line.toLowerCase().startsWith("content-length:")) {
                        try { contentLength = Integer.parseInt(line.substring(15).trim()); } catch (NumberFormatException e) { contentLength = -1; }
                        hasContentLength = contentLength >= 0;
                    } else if (line.regionMatches(true, 0, "Authorization:", 0, 14)) {
                        authorization = line.substring(14).trim();
                    } else if (line.regionMatches(true, 0, "Cookie:", 0, 7)) {
                        cookie = line.substring(7).trim();
                    } else if (line.regionMatches(true, 0, "X-Content-SHA256:", 0, 17)) {
                        uploadSha256 = line.substring(17).trim();
                    }
                }

                // Body reads are counted so an early reply can drain the rest: closing with unread data resets the connection.
                final long[] bodyRead = {0};
                InputStream bodyIn = new java.io.FilterInputStream(is) {
                    @Override public int read() throws IOException { int b = super.read(); if (b >= 0) bodyRead[0]++; return b; }
                    @Override public int read(byte[] buf, int off, int len) throws IOException { int n = super.read(buf, off, len); if (n > 0) bodyRead[0] += n; return n; }
                };

                // Optional pairing token: once files/companion-pairing/api-token exists, every /api/ call needs "Authorization: Bearer <token>".
                String token = apiToken();
                if (token != null && path.startsWith("/api/") && !authorized(token, authorization, cookie)) {
                    reply(os, 401, "Unauthorized", "Unauthorized");
                    drainBody(is, contentLength, 0);
                    return;
                }

                // 1️⃣ 화면 UI 전송 (프론트엔드 - 인라인 플레이어 + 🚀 텍스트 에디터 탑재 + 🚀 드래그 앤 드롭 지원)
                if (method.equals("GET") && path.equals("/")) {
                    String html = "<!DOCTYPE html><html><head><meta charset='utf-8'><meta name='viewport' content='width=device-width, initial-scale=1'>" +
                            "<title>Y1 File Manager</title><style>" +
                            // 🚀 [디자인 수정] 바탕색 및 기본 글꼴 (Material Dark Theme 기반)
                            "body{font-family:'Roboto', 'Segoe UI', sans-serif; background:#1E1E24; color:#E0E0E0; padding:20px; text-align:center; max-width:800px; margin:0 auto; padding-bottom:120px;} " +
                            "input, select, button{font-size:14px; padding:10px 16px; margin:5px; border-radius:20px; border:none; outline:none; transition:0.2s;} " +
                            "input[type=text]{width:calc(100% - 120px); background:#2A2A35; color:#E0E0E0; border-radius:12px; padding:12px;} " +

                            // 🚀 [디자인 수정] 버튼 색상 (보라색 포인트 & 모던 톤)
                            "button{background:#B39DDB; color:#121212; font-weight:600; cursor:pointer;} " + // 기본 버튼 (연한 보라)
                            "button:hover{background:#9575CD;} " +
                            "button.danger{background:#424250; color:#E57373;} " + // 삭제/취소 버튼 (어두운 회색 바탕, 빨간 글씨)
                            "button.danger:hover{background:#EF5350; color:#fff;} " +
                            "button.action{background:#383848; color:#B39DDB;} " + // 서브 액션 버튼 (어두운 바탕, 보라색 글씨)
                            "button.action:hover{background:#454555;} " +

                            // 🚀 [디자인 수정] 박스 및 리스트 아이템
                            ".box{background:#252530; padding:20px; border-radius:16px; margin:15px 0; text-align:left; box-shadow:0 4px 6px rgba(0,0,0,0.3);} " +
                            ".item{display:flex; justify-content:space-between; align-items:center; padding:12px; border-bottom:1px solid #333340; cursor:pointer; transition:0.2s;} " +
                            ".item:last-child{border-bottom:none;} " +
                            ".item:hover{background:#2D2D3A; border-radius:8px;} " +
                            ".item-left{display:flex; align-items:center; flex-grow:1; overflow:hidden; gap:12px;} " +
                            ".item-name{white-space:nowrap; overflow:hidden; text-overflow:ellipsis; font-weight:500;} " +
                            ".thumb{width:40px; height:40px; object-fit:cover; border-radius:8px; background:#1A1A20;} " +
                            ".icon{font-size:22px; width:40px; text-align:center; color:#B39DDB;} " + // 아이콘도 연보라 톤으로 통일
                            ".btn-group{display:flex; gap:6px;} " +

                            // 오디오 플레이어
                            "#audioBox{position:fixed; bottom:0; left:0; right:0; background:#252530; border-top:1px solid #454555; padding:15px; display:none; z-index:100; box-shadow:0 -2px 10px rgba(0,0,0,0.5);} " +
                            "audio{width:100%; max-width:800px; margin:0 auto; display:block; outline:none; border-radius:24px;} " +

                            // 드래그 앤 드롭 애니메이션
                            "#uploadBox{transition:0.3s; border:2px dashed #454555;} " +
                            "#uploadBox.dragover{background:#2D2D3A; border:2px dashed #B39DDB;} " +

                            // 텍스트 에디터 모달
                            "#editorBox{position:fixed; top:0; left:0; width:100%; height:100%; background:rgba(18,18,22,0.95); z-index:200; padding:20px; box-sizing:border-box; display:none;} " +
                            "#editorArea{width:100%; height:calc(100% - 120px); background:#1E1E24; color:#E0E0E0; font-family:'Courier New', monospace; font-size:15px; border:1px solid #454555; border-radius:12px; padding:15px; resize:none; box-shadow:inset 0 2px 5px rgba(0,0,0,0.3);} " +
                            "#editorTitle{color:#B39DDB; margin-top:0; white-space:nowrap; overflow:hidden; text-overflow:ellipsis; font-weight:600;}" +
                            "</style></head><body>" +

                            "<h2 style='color:#E0E0E0; font-weight:600; letter-spacing:0.5px;'>📁 Y1 File Manager</h2>" +

                            // 업로드/폴더생성 박스
                            "<div class='box' id='uploadBox'>" +
                            "<div style='font-size:16px; margin-bottom:12px; font-weight:500; color:#B39DDB;'>📍 <span id='currentPathText'>/</span></div>" +
                            "<div style='text-align:center; color:#9E9E9E; font-size:13px; margin-bottom:20px; padding-bottom:15px; border-bottom:1px solid #333340;'>💡 <b>Drag & Drop</b> files anywhere in this box to upload instantly!</div>" +
                            "<div style='display:flex; gap:8px; margin-bottom:15px;'>" +
                            "<input type='text' id='fName' placeholder='New folder name...'>" +
                            "<button onclick='createFolder()'>Create</button></div>" +
                            "<div style='display:flex; gap:8px; align-items:center;'>" +
                            "<input type='file' id='fInput' multiple accept='*/*' style='flex-grow:1; color:#9E9E9E;'>" +
                            "<button onclick='uploadAll()' class='action'>Upload Here</button></div>" +
                            "<div id='status' style='margin-top:12px; color:#81C784; font-weight:600; font-size:14px;'></div>" +
                            "</div>" +

                            // 🚀 [추가] Last.fm Login Box
                            "<div class='box'>" +
                            "<h3 style='margin-top:0; color:#B39DDB; font-size:16px;'>🎵 Maloja Connect</h3>" +
                            "<div style='display:flex; gap:8px;'>" +
                            "<input type='text' id='lfmUser' placeholder='Username' style='flex:1;'>" +
                            "<input type='password' id='lfmPass' placeholder='Maloja API key' style='flex:1; background:#2A2A35; color:#E0E0E0; border-radius:12px; padding:12px; font-size:14px; border:none; outline:none;'>" +
                            "<button class='action' onclick='loginLastFm()'>Login</button>" +
                            "</div>" +
                            "</div>" +

                            // 파일 리스트 박스
                            "<div class='box' id='fileList'>Loading...</div>" +

                            // 플로팅 오디오 플레이어
                            "<div id='audioBox'>" +
                            "<div id='audioTitle' style='max-width:800px; margin:0 auto 12px; font-weight:600; white-space:nowrap; overflow:hidden; text-overflow:ellipsis; color:#B39DDB;'></div>" +
                            "<audio id='audioPlayer' controls controlsList='nodownload'></audio>" +
                            "</div>" +

                            // 전체화면 텍스트 에디터
                            "<div id='editorBox'>" +
                            "<h3 id='editorTitle'>📝 Edit File</h3>" +
                            "<textarea id='editorArea' spellcheck='false' wrap='off'></textarea>" +
                            "<div style='display:flex; gap:12px; margin-top:15px;'>" +
                            "<button class='action' style='flex:1; background:#B39DDB; color:#121212;' onclick='saveFile()'>💾 Save Settings</button>" +
                            "<button class='danger' style='flex:1;' onclick='closeEditor()'>Cancel</button>" +
                            "</div></div>" +

                            "<script>" +
                            "var _f=window.fetch.bind(window);window.fetch=function(u,o){return _f(u,o).then(function(r){if(r.status!==401)return r;var t=prompt('Y1 access token');if(!t)return r;document.cookie='y1t='+encodeURIComponent(t)+'; path=/; SameSite=Strict';return _f(u,o);});};" +
                            "let currentPath = '';" +
                            "function loadList() {" +
                            "  fetch('/api/list?dir=' + encodeURIComponent(currentPath)).then(r=>r.json()).then(data => {" +
                            "    document.getElementById('currentPathText').innerText = '/' + currentPath;" +
                            "    let html = '';" +
                            "    if(currentPath !== '') html += `<div class='item' onclick='goUp()'><div class='item-left'><div class='icon'>🔙</div><b style='color:#B39DDB;'>[Go Back]</b></div></div>`;" +
                            "    data.forEach(f => {" +
                            "      let ext = f.name.split('.').pop().toLowerCase();" +
                            "      let isImg = ['jpg','jpeg','png','webp','gif'].includes(ext);" +
                            "      let isAudio = ['mp3','flac','wav','ogg','m4a','aac'].includes(ext);" +
                            "      let isText = ['json','txt','xml','ini','md','m3u','m3u8','eq'].includes(ext);" +
                            "      let fullPath = currentPath ? currentPath + '/' + f.name : f.name;" +
                            "      let safePath = encodeURIComponent(fullPath);" +

                            "      let iconHtml = f.isDir ? `<div class='icon'>📁</div>` : " +
                            "                     isImg ? `<img src='/api/file?path=${safePath}' class='thumb' loading='lazy'>` : " +
                            "                     isAudio ? `<div class='icon'>🎵</div>` : " +
                            "                     isText ? `<div class='icon'>📝</div>` : `<div class='icon'>📄</div>`;" +

                            "      let rowAction = f.isDir ? `onclick=\"goInto('${f.name.replace(/'/g, \"\\\\'\")}')\"` : " +
                            "                      isAudio ? `onclick=\"playAudio('${safePath}', '${f.name.replace(/'/g, \"\\\\'\")}')\"` : " +
                            "                      isText ? `onclick=\"openEditor(event, '${safePath}', '${f.name.replace(/'/g, \"\\\\'\")}')\"` : " +
                            "                      isImg ? `onclick=\"window.open('/api/file?path=${safePath}', '_blank')\"` : '';" +

                            // (기존 코드)
                            "      let editBtn = isText ? `<button class='action' onclick=\"openEditor(event, '${safePath}', '${f.name.replace(/'/g, \"\\\\'\")}')\">Edit</button>` : '';" +
                            "      let renameBtn = `<button class='action' onclick=\"renameItem(event, '${f.name.replace(/'/g, \"\\\\'\")}')\">Rename</button>`;" +

                            // 🚀 [여기서부터 수정!] 다운로드 버튼 변수를 새로 만들고, html += 조립 부분에 ${downloadBtn}을 끼워 넣습니다.
                            "      let downloadBtn = f.isDir ? '' : `<button class='action' style='background:#81C784; color:#121212;' onclick=\"event.stopPropagation(); window.location.href='/api/download?path=${safePath}';\">⬇️ Down</button>`;" +

                            "      html += `<div class='item' ${rowAction}>` +" +
                            "              `<div class='item-left'>${iconHtml}<span class='item-name'>${f.name}</span></div>` +" +
                            "              `<div class='btn-group'>${downloadBtn}${editBtn}${renameBtn}<button class='danger' onclick=\"deleteItem(event, '${f.name.replace(/'/g, \"\\\\'\")}')\">Delete</button></div>` +" +
                            "              `</div>`;" +
                            "    });" +
                            "    if(data.length===0 && currentPath === '') html += '<div style=\"padding:15px; color:#9E9E9E;\">No files found.</div>';" +
                            "    document.getElementById('fileList').innerHTML = html;" +
                            "  });" +
                            "}" +
                            "function goInto(dirName) { currentPath = currentPath ? currentPath + '/' + dirName : dirName; loadList(); }" +
                            "function goUp() { let parts = currentPath.split('/'); parts.pop(); currentPath = parts.join('/'); loadList(); }" +

                            "function playAudio(path, name) {" +
                            "  document.getElementById('audioBox').style.display = 'block';" +
                            "  document.getElementById('audioTitle').innerText = '▶ ' + name;" +
                            "  let player = document.getElementById('audioPlayer');" +
                            "  player.src = '/api/file?path=' + path;" +
                            "  player.play();" +
                            "}" +

                            "let editingPath = '';" +
                            "function openEditor(e, path, name) {" +
                            "  if(e) e.stopPropagation();" +
                            "  editingPath = path;" +
                            "  document.getElementById('editorTitle').innerText = '📝 Editing: ' + name;" +
                            "  document.getElementById('editorArea').value = 'Loading content...';" +
                            "  document.getElementById('editorBox').style.display = 'block';" +
                            "  fetch('/api/file?path=' + path).then(r => r.text()).then(txt => {" +
                            "    document.getElementById('editorArea').value = txt;" +
                            "  });" +
                            "}" +
                            "function closeEditor() { document.getElementById('editorBox').style.display = 'none'; editingPath=''; }" +
                            "function saveFile() {" +
                            "  let content = document.getElementById('editorArea').value;" +
                            "  fetch('/api/save?path=' + editingPath, { method: 'POST', body: content }).then(() => {" +
                            "    alert('✅ File saved successfully!'); closeEditor();" +
                            "  }).catch(e => alert('Failed to save.'));" +
                            "}" +

                            "function createFolder() { " +
                            "  var n = document.getElementById('fName').value; if(!n) return;" +
                            "  fetch('/api/create?dir=' + encodeURIComponent(currentPath) + '&name=' + encodeURIComponent(n), {method:'POST'}).then(()=>{ document.getElementById('fName').value=''; loadList();});" +
                            "}" +
                            "function renameItem(e, oldName) { " +
                            "  e.stopPropagation();" +
                            "  var newName = prompt('Enter new name for: ' + oldName, oldName);" +
                            "  if(!newName || newName === oldName) return;" +
                            "  fetch('/api/rename?dir=' + encodeURIComponent(currentPath) + '&old=' + encodeURIComponent(oldName) + '&new=' + encodeURIComponent(newName), {method:'POST'}).then(()=>{ loadList();});" +
                            "}" +
                            "function loginLastFm() {" +
                            "  var u = document.getElementById('lfmUser').value;" +
                            "  var p = document.getElementById('lfmPass').value;" +
                            "  if(!u || !p) { alert('Please enter both username and password.'); return; }" +
                            "  fetch('/api/lastfm_login', {method:'POST', headers:{'Content-Type':'application/x-www-form-urlencoded'}, body:'user=' + encodeURIComponent(u) + '&pass=' + encodeURIComponent(p)}).then(r=>r.text()).then(res=>{" +
                            "    if(res === 'OK') { alert('Maloja Logged In Successfully!'); document.getElementById('lfmUser').value=''; document.getElementById('lfmPass').value=''; }" +
                            "    else alert('Login Failed: ' + res);" +
                            "  });" +
                            "}" +
                            "function deleteItem(e, name) { " +
                            "  e.stopPropagation();" +
                            "  if(!confirm('Delete ' + name + '?')) return;" +
                            "  fetch('/api/delete?path=' + encodeURIComponent(currentPath ? currentPath + '/' + name : name), {method:'POST'}).then(()=>loadList());" +
                            "}" +

                            "async function uploadAll(droppedFiles) { " +
                            "  var files = droppedFiles || document.getElementById('fInput').files; var st = document.getElementById('status'); " +
                            "  if(files.length === 0) return;" +
                            "  for(var i=0; i<files.length; i++) { " +
                            "    st.innerText = 'Uploading: ' + files[i].name + ' (' + (i+1) + '/' + files.length + ')'; " +
                            "    await fetch('/api/upload?dir=' + encodeURIComponent(currentPath) + '&name=' + encodeURIComponent(files[i].name), {method:'POST', body:files[i]}); " +
                            "  } " +
                            "  st.innerText = '✅ Upload Complete!'; document.getElementById('fInput').value=''; loadList();" +
                            "}" +

                            "async function uploadFolderItems(fileList) { " +
                            "  var st = document.getElementById('status'); " +
                            "  for(var i=0; i<fileList.length; i++) { " +
                            "    let item = fileList[i]; " +
                            "    let displayPath = item.path ? item.path + item.file.name : item.file.name; " +
                            "    st.innerText = 'Uploading: ' + displayPath + ' (' + (i+1) + '/' + fileList.length + ')'; " +
                            "    let targetDir = currentPath; " +
                            "    if(item.path) { " +
                            "       let subDir = item.path.replace(/\\/$/, ''); " +
                            "       targetDir = currentPath ? currentPath + '/' + subDir : subDir; " +
                            "    } " +
                            "    await fetch('/api/upload?dir=' + encodeURIComponent(targetDir) + '&name=' + encodeURIComponent(item.file.name), {method:'POST', body:item.file}); " +
                            "  } " +
                            "  st.innerText = '✅ Folder Upload Complete!'; loadList();" +
                            "}" +

                            "let dropZone = document.getElementById('uploadBox');" +
                            "dropZone.addEventListener('dragover', function(e) { e.preventDefault(); dropZone.classList.add('dragover'); });" +
                            "dropZone.addEventListener('dragleave', function(e) { e.preventDefault(); dropZone.classList.remove('dragover'); });" +
                            "dropZone.addEventListener('drop', function(e) { " +
                            "  e.preventDefault(); dropZone.classList.remove('dragover'); " +
                            "  let items = e.dataTransfer.items; " +
                            "  if(!items) { if(e.dataTransfer.files.length > 0) uploadAll(e.dataTransfer.files); return; } " +
                            "  " +
                            "  document.getElementById('status').innerText = 'Scanning dropped items...'; " +
                            "  let filesToUpload = []; " +
                            "  let pending = 0; " +
                            "  " +
                            "  function scanEntry(item, path) { " +
                            "    if(item.isFile) { " +
                            "      pending++; " +
                            "      item.file(f => { filesToUpload.push({file: f, path: path}); pending--; checkDone(); }); " +
                            "    } else if(item.isDirectory) { " +
                            "      let dirReader = item.createReader(); " +
                            "      pending++; " +
                            "      dirReader.readEntries(entries => { " +
                            "        entries.forEach(entry => scanEntry(entry, path + item.name + '/')); " +
                            "        pending--; checkDone(); " +
                            "      }); " +
                            "    } " +
                            "  } " +
                            "  function checkDone() { " +
                            "    if(pending === 0) { " +
                            "      if(filesToUpload.length > 0) uploadFolderItems(filesToUpload); " +
                            "      else document.getElementById('status').innerText = 'No files found.'; " +
                            "    } " +
                            "  } " +
                            "  for(let i=0; i<items.length; i++) { " +
                            "    let entry = items[i].webkitGetAsEntry(); " +
                            "    if(entry) scanEntry(entry, ''); " +
                            "  } " +
                            "});" +

                            "window.onload = loadList;" +
                            "</script></body></html>";

                    os.write(("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=UTF-8\r\n\r\n" + html).getBytes("UTF-8"));
                }
// [API] list
                else if (method.equals("GET") && path.startsWith("/api/list")) {
                    String dirStr = param(path, "dir");
                    File targetDir = resolve(dirStr == null ? "" : dirStr);
                    if (targetDir == null) { reply(os, 403, "Forbidden", "Path outside media root"); }
                    else if (!targetDir.isDirectory()) { reply(os, 404, "Not Found", "Not a directory"); }
                    else {
                        File[] files = targetDir.listFiles();
                        StringBuilder json = new StringBuilder("[");
                        if (files != null) {
                            for (int i=0; i<2; i++) {
                                for (File f : files) {
                                    boolean isDir = f.isDirectory();
                                    if ((i == 0 && isDir) || (i == 1 && !isDir)) {
                                        if (json.length() > 1) json.append(",");
                                        json.append("{\"name\":\"").append(f.getName().replace("\\", "\\\\").replace("\"", "\\\"")).append("\",\"isDir\":").append(isDir).append(",\"size\":").append(isDir ? 0 : f.length()).append("}");
                                    }
                                }
                            }
                        }
                        json.append("]");
                        reply(os, 200, "OK", json.toString(), "application/json; charset=UTF-8");
                    }
                }

                // [API] create folder
                else if (method.equals("POST") && path.startsWith("/api/create")) {
                    String dirStr = param(path, "dir"), name = param(path, "name");
                    File targetDir = resolve(dirStr == null ? "" : dirStr);
                    if (targetDir == null || badName(name)) { reply(os, 400, "Bad Request", "Invalid path or name"); }
                    else {
                        File newDir = new File(targetDir, name);
                        if (newDir.isDirectory() || newDir.mkdirs()) reply(os, 200, "OK", "OK");
                        else reply(os, 500, "Internal Server Error", "Could not create folder");
                    }
                }

                // [API] delete (never the media root itself)
                else if (method.equals("POST") && path.startsWith("/api/delete")) {
                    File target = resolve(param(path, "path"));
                    if (target == null || target.equals(rootFolder.getCanonicalFile()) || param(path, "path").isEmpty()) { reply(os, 400, "Bad Request", "Invalid path"); }
                    else if (!target.exists()) { reply(os, 404, "Not Found", "Not Found"); }
                    else {
                        deleteFileOrFolder(target);
                        if (target.exists()) reply(os, 500, "Internal Server Error", "Could not delete");
                        else reply(os, 200, "OK", "OK");
                    }
                }

                // [API] rename
                else if (method.equals("POST") && path.startsWith("/api/rename")) {
                    String dirStr = param(path, "dir"), oldName = param(path, "old"), newName = param(path, "new");
                    File targetDir = resolve(dirStr == null ? "" : dirStr);
                    if (targetDir == null || badName(oldName) || badName(newName)) { reply(os, 400, "Bad Request", "Invalid path or name"); }
                    else {
                        File oldFile = new File(targetDir, oldName), newFile = new File(targetDir, newName);
                        if (!oldFile.exists()) reply(os, 404, "Not Found", "Not Found");
                        else if (newFile.exists()) reply(os, 409, "Conflict", "Name already exists");
                        else if (oldFile.renameTo(newFile)) reply(os, 200, "OK", "OK");
                        else reply(os, 500, "Internal Server Error", "Could not rename");
                    }
                }

                // 🚀 [추가] Last.fm API Login via Web
                else if (method.equals("POST") && path.startsWith("/api/lastfm_login")) {
                    String form = "?" + readBody(bodyIn, contentLength); // credentials come in the POST body, never the URL
                    String user = param(form, "user"), pass = param(form, "pass");
                    if (user == null) user = "";
                    if (pass == null) pass = "";

                    final String[] result = new String[1];
                    final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
                    com.themoon.y1.managers.LastFmManager.getInstance(context).login(user, pass, new com.themoon.y1.managers.LastFmManager.LoginCallback() {
                        @Override
                        public void onSuccess() {
                            result[0] = "OK";
                            latch.countDown();
                        }
                        @Override
                        public void onError(String errorMsg) {
                            result[0] = errorMsg;
                            latch.countDown();
                        }
                    });
                    
                    try { latch.await(15, java.util.concurrent.TimeUnit.SECONDS); } catch(Exception e){}
                    if (result[0] == null) result[0] = "Timeout or Network Error";
                    
                    os.write(("HTTP/1.1 200 OK\r\n\r\n" + result[0]).getBytes("UTF-8"));
                }

                // [API] v1 device status
                else if (method.equals("GET") && path.startsWith("/api/v1/status")) {
                    try {
                        reply(os, 200, "OK", DeviceStatus.build(context, rootFolder).toString(), "application/json; charset=UTF-8");
                    } catch (org.json.JSONException e) {
                        reply(os, 500, "Internal Server Error", "Status unavailable");
                    }
                }

                // [API] v1 manifest: every file under dir with size and mtime (no hashes; use /api/v1/hash per file)
                else if (method.equals("GET") && path.startsWith("/api/v1/manifest")) {
                    String dirStr = param(path, "dir");
                    File dir = resolve(dirStr == null ? "" : dirStr);
                    if (dir == null) { reply(os, 403, "Forbidden", "Path outside media root"); }
                    else if (!dir.isDirectory()) { reply(os, 404, "Not Found", "Not a directory"); }
                    else {
                        os.write("HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=UTF-8\r\nConnection: close\r\n\r\n{\"files\":[".getBytes("UTF-8"));
                        writeManifest(dir, rootFolder.getCanonicalPath().length() + 1, os, new boolean[]{true}, 0);
                        os.write("]}".getBytes("UTF-8"));
                    }
                }

                // [API] v1 library: the tags the launcher already read (files/library_cache.txt, "M|path|title|artist|album|year|genre|track")
                else if (method.equals("GET") && path.startsWith("/api/v1/library")) {
                    File cache = new File(context.getFilesDir(), "library_cache.txt");
                    if (!cache.isFile()) { reply(os, 404, "Not Found", "Library not scanned yet"); }
                    else {
                        String prefix = rootFolder.getCanonicalPath() + "/";
                        DurationIndex.start(context.getFilesDir(), rootFolder);
                        os.write("HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=UTF-8\r\nConnection: close\r\n\r\n{\"songs\":[".getBytes("UTF-8"));
                        java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(new FileInputStream(cache), "UTF-8"));
                        try {
                            boolean first = true;
                            String cl;
                            while ((cl = br.readLine()) != null) {
                                String[] p = cl.split("\\|");
                                if (p.length < 8 || !p[0].equals("M")) continue;
                                String rel = p[1].startsWith(prefix) ? p[1].substring(prefix.length()) : p[1];
                                String row = (first ? "" : ",") + "{\"path\":" + jsonStr(rel) + ",\"title\":" + jsonStr(p[2])
                                    + ",\"artist\":" + jsonStr(p[3]) + ",\"album\":" + jsonStr(p[4]) + ",\"year\":" + jsonStr(p[5])
                                    + ",\"seconds\":" + DurationIndex.seconds(rel, new File(rootFolder, rel).length()) + "}";
                                os.write(row.getBytes("UTF-8"));
                                first = false;
                            }
                        } finally { br.close(); }
                        // lengths of every file under Music/, including songs the launcher has not scanned yet
                        StringBuilder durs = new StringBuilder("],\"durations\":{");
                        boolean firstDur = true;
                        for (java.util.Map.Entry<String, long[]> e : DurationIndex.entries().entrySet()) {
                            if (e.getValue()[1] <= 0 || new File(rootFolder, e.getKey()).length() != e.getValue()[0]) continue;
                            durs.append(firstDur ? "" : ",").append(jsonStr(e.getKey())).append(':').append(e.getValue()[1]);
                            firstDur = false;
                        }
                        os.write(durs.append("}}").toString().getBytes("UTF-8"));
                    }
                }

                // [API] v1 SHA-256 of one file
                else if (method.equals("GET") && path.startsWith("/api/v1/hash")) {
                    String rel = param(path, "path");
                    File f = rel == null || rel.isEmpty() ? null : resolve(rel);
                    if (f == null) { reply(os, 400, "Bad Request", "Invalid path"); }
                    else if (!f.isFile()) { reply(os, 404, "Not Found", "Not Found"); }
                    else {
                        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
                        FileInputStream in = new FileInputStream(f);
                        try {
                            byte[] buf = new byte[8192];
                            int n;
                            while ((n = in.read(buf)) != -1) md.update(buf, 0, n);
                        } finally { in.close(); }
                        StringBuilder hex = new StringBuilder(64);
                        for (byte v : md.digest()) hex.append(String.format(Locale.US, "%02x", v & 0xff));
                        reply(os, 200, "OK", "{\"sha256\":\"" + hex + "\",\"size\":" + f.length() + "}", "application/json; charset=UTF-8");
                    }
                }

                // [API] read file
                else if (method.equals("GET") && path.startsWith("/api/file")) {
                    String rel = param(path, "path");
                    File targetFile = rel == null ? null : resolve(rel);
                    if (targetFile == null) { reply(os, 403, "Forbidden", "Path outside media root"); }
                    else if (!targetFile.exists() || targetFile.isDirectory()) { reply(os, 404, "Not Found", "Not Found"); }
                    else {
                        String mimeType = "application/octet-stream";
                        String lowerName = targetFile.getName().toLowerCase();
                        if (lowerName.endsWith(".mp3")) mimeType = "audio/mpeg";
                        else if (lowerName.endsWith(".flac")) mimeType = "audio/flac";
                        else if (lowerName.endsWith(".wav")) mimeType = "audio/wav";
                        else if (lowerName.endsWith(".ogg")) mimeType = "audio/ogg";
                        else if (lowerName.endsWith(".m4a") || lowerName.endsWith(".aac")) mimeType = "audio/mp4";
                        else if (lowerName.endsWith(".jpg") || lowerName.endsWith(".jpeg")) mimeType = "image/jpeg";
                        else if (lowerName.endsWith(".png")) mimeType = "image/png";
                        else if (lowerName.endsWith(".json")) mimeType = "application/json";
                        else if (lowerName.endsWith(".txt") || lowerName.endsWith(".m3u") || lowerName.endsWith(".m3u8") || lowerName.endsWith(".eq")) mimeType = "text/plain";
                        sendFile(os, targetFile, "Content-Type: " + mimeType + "\r\n");
                    }
                }

                // 6️⃣ [API] 파일 업로드
                else if (method.equals("POST") && path.startsWith("/api/upload")) {
                    String dirStr = param(path, "dir"), name = param(path, "name");
                    if (dirStr == null) dirStr = "";
                    if (name == null) name = "unnamed.file";

                    try {
                        if (!hasContentLength) throw new IllegalArgumentException("Missing Content-Length");
                        VerifiedUpload.store(rootFolder, dirStr, name, bodyIn, contentLength, uploadSha256);
                        reply(os, 200, "OK", "OK");
                    } catch (IllegalArgumentException | java.io.EOFException e) {
                        reply(os, 400, "Bad Request", String.valueOf(e.getMessage()));
                    } catch (VerifiedUpload.NoSpaceException e) {
                        reply(os, 507, "Insufficient Storage", "Not enough free space");
                    } catch (IOException e) {
                        reply(os, 500, "Internal Server Error", "Could not save upload");
                    }
                }

                // [API] save text file (atomic, via VerifiedUpload)
                else if (method.equals("POST") && path.startsWith("/api/save")) {
                    String rel = param(path, "path");
                    File target = rel == null || rel.isEmpty() ? null : resolve(rel);
                    if (target == null || target.isDirectory() || !hasContentLength) { reply(os, 400, "Bad Request", "Invalid path or missing Content-Length"); }
                    else if (contentLength > 1048576) { reply(os, 413, "Payload Too Large", "Text files are limited to 1 MiB"); }
                    else {
                        File parent = target.getParentFile();
                        String root = rootFolder.getCanonicalPath();
                        String dir = parent.getPath().length() > root.length() ? parent.getPath().substring(root.length() + 1) : "";
                        try {
                            VerifiedUpload.store(rootFolder, dir, target.getName(), bodyIn, contentLength, uploadSha256);
                            reply(os, 200, "OK", "OK");
                        } catch (IllegalArgumentException | java.io.EOFException e) {
                            reply(os, 400, "Bad Request", String.valueOf(e.getMessage()));
                        } catch (VerifiedUpload.NoSpaceException e) {
                            reply(os, 507, "Insufficient Storage", "Not enough free space");
                        } catch (IOException e) {
                            reply(os, 500, "Internal Server Error", "Could not save file");
                        }
                    }
                }

                // [API] download
                else if (method.equals("GET") && path.startsWith("/api/download")) {
                    String rel = param(path, "path");
                    File targetFile = rel == null ? null : resolve(rel);
                    if (targetFile == null) { reply(os, 403, "Forbidden", "Path outside media root"); }
                    else if (!targetFile.exists() || targetFile.isDirectory()) { reply(os, 404, "Not Found", "Not Found"); }
                    else sendFile(os, targetFile, "Content-Type: application/octet-stream\r\nContent-Disposition: attachment; filename=\"" + targetFile.getName().replace("\"", "").replace("\r", "").replace("\n", "") + "\"\r\n");
                }
                else {
                    reply(os, 404, "Not Found", "Unknown endpoint");
                }
                os.flush();
                if (method.equals("POST") && hasContentLength) drainBody(is, contentLength, bodyRead[0]);
            } catch (Exception e) {}
            finally {
                activeConnections.decrementAndGet();
                try { socket.close(); } catch (Exception e) {}
            }
        }
    }
}