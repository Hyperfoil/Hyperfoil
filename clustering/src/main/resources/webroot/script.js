const INTERRUPT_SIGNAL = "__HYPERFOIL_INTERRUPT_SIGNAL__"
const PAGER_MAGIC = "__HYPERFOIL_PAGER_MAGIC__\n"
const EDIT_MAGIC = "__HYPERFOIL_EDIT_MAGIC__"
const BENCHMARK_FILE_LIST = "__HYPERFOIL_BENCHMARK_FILE_LIST__\n"
const DOWNLOAD_MAGIC = "__HYPERFOIL_DOWNLOAD_MAGIC__"
const DIRECT_DOWNLOAD_MAGIC = "__HYPERFOIL_DIRECT_DOWNLOAD_MAGIC__\n";
const DIRECT_DOWNLOAD_END = "__HYPERFOIL_DIRECT_DOWNLOAD_END__\n";
const SESSION_START = "__HYPERFOIL_SESSION_START__\n";
const TIMED_INPUT = "__HYPERFOIL_TIMED_INPUT__\n";
const TIMED_INPUT_OFF = "__HYPERFOIL_TIMED_INPUT_OFF__\n";
const RAW_HTML_START = "__HYPERFOIL_RAW_HTML_START__"
const RAW_HTML_END = "__HYPERFOIL_RAW_HTML_END__"
const SET_TERM_SIZE = "__HYPERFOIL_SET_TERM_SIZE__"
const SEND_NOTIFICATIONS = "__HYPERFOIL_SEND_NOTIFICATIONS__"
const NOTIFICATION = "__HYPERFOIL_NOTIFICATION__"
const LOAD_FILE = "__HYPERFOIL_LOAD_FILE__"
const PROMPT = "[hyperfoil]$ "
const UPLOAD_URL = "__HYPERFOIL_UPLOAD_URL__"

const ansiUp = new AnsiUp();
const gauge = document.getElementById("gauge")
const waitForConnection = document.getElementById("waitForConnection")
const resultWindow = document.getElementById("result");
var logo = document.getElementById("logo");
const command = document.getElementById("command");
command.remove();
const warning = document.getElementById('warning')
const upload = document.getElementById("upload");
upload.remove();
const pager = document.getElementById("pager");
const editor = document.getElementById("editor");
const reconnecting = document.getElementById("reconnecting")
const tokenFrame = document.getElementById("token-frame");
tokenFrame.onload = () => {
   authToken = tokenFrame.contentDocument.body.innerText
}
document.onkeydown = event => defaultKeyDown(event)
window.onresize = event => setTermSize()
var timedInput = false

const sessionId = 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, function(c) {
    var r = Math.random() * 16 | 0, v = c == 'x' ? r : (r & 0x3 | 0x8);
    return v.toString(16);
  });

let socket = createWebSocket()

function createWebSocket() {
   const wsProtocol = window.location.protocol === "https:" ? "wss://" : "ws://"
   const s = new WebSocket(wsProtocol + window.location.host + "/?" + sessionId);
   s.onmessage = (event) => {
      addResultToWindow(event.data);
   };
   s.onclose = () => {
      command.remove();
      socket = createWebSocket();
   }
   s.onopen = () => {
      waitForConnection.remove()
      reconnecting.style.visibility = 'hidden'
      if (resultWindow.lastChild) {
         resultWindow.lastChild.appendChild(command)
      } else {
         resultWindow.appendChild(command)
      }
      command.focus()
      setTermSize()
      if (Notification.permission === 'granted') {
         sendCommand(SEND_NOTIFICATIONS)
      }
   }
   s.onerror = (e) => {
      console.error(e)
      command.remove();
      reconnecting.style.visibility = 'visible'
   }
   return s;
}

function sendCommand(command) {
   if (socket && socket.readyState == 1) {
      socket.send(command);
   } else {
      setTimeout(() => sendCommand(command), 1000)
   }
}

function setTermSize() {
   const charWidth = (gauge.offsetWidth + 1) / 20
   if (charWidth > 0) {
      const width = Math.floor(window.innerWidth / charWidth) - 2
      const height = Math.floor(window.innerHeight / gauge.offsetHeight) - 2
      sendCommand(SET_TERM_SIZE + width + "x" + height)
   }
}

command.addEventListener("keydown", (event) => {
   if (logo) {
      logo.classList.add("logo-exit")
      setTimeout(() => {
         if (logo) {
            logo.remove()
            logo = undefined
         }
      }, 2000)
   }
   if (event.key === "Enter") {
      event.preventDefault();
      sendCommand(command.value + '\n');
      command.value = "";
      warning.style.height = 0
      warning.innerText = ""
   } else if (event.key === "Tab") {
      event.preventDefault();
      sendCommand(command.value + '\t');
      command.value = "";
   } else if (event.key === "Backspace" && command.selectionStart === 0) {
      command.remove();
      const lastLine = resultWindow.lastChild
      const prev = lastLine.lastChild
      if (prev) {
         if (prev.nodeType === Node.TEXT_NODE) {
            prev.nodeValue = prev.nodeValue.slice(0, -1)
         } else if (prev.innerText !== PROMPT) {
            prev.innerText = prev.innerText.slice(0, -1)
            if (prev.innerText.length === 0) {
               prev.remove()
            }
         }
      }
      lastLine.appendChild(command)
      command.focus();
      sendCommand('\b');
   } else if (event.key === "ArrowUp") {
      sendCommand('\033[A');
   } else if (event.key === "ArrowDown") {
      sendCommand('\033[B');
   } else if (event.key === "ArrowLeft" && command.selectionStart === 0) {
      command.remove()
      const lastLine = resultWindow.lastChild
      const prev = lastLine.lastChild
      let lastChar = undefined
      if (prev && prev.nodeType === Node.TEXT_NODE) {
         lastChar = prev.nodeValue.slice(-1);
         prev.nodeValue = prev.nodeValue.slice(0, -1);
      } else if (prev.innerText !== PROMPT) {
         lastChar = prev.innerText.slice(-1);
         prev.innerText = prev.innerText.slice(0, -1);
         if (prev.innerText.length === 0) {
            prev.remove()
         }
      }
      if (lastChar !== undefined) {
         command.value = lastChar + command.value;
         sendCommand('\b');
         command.selectionStart = 0
      }
      lastLine.appendChild(command)
      command.focus()
   } else if (event.key === "Escape" || (event.key == 'c' && event.ctrlKey)) {
      event.preventDefault();
      command.remove();
      const prev = resultWindow.lastChild?.lastChild
      if (prev == null || prev.innerText === PROMPT) {
         resultWindow.lastChild.innerHTML += '<span class="ctrl-c">' + command.value + "</span>"
      } else {
         prev.innerText += command.value
         prev.classList.add("ctrl-c")
      }
      command.value = ""
      warning.style.height = 0
      warning.innerText = ""
      resultWindow.appendChild(command)
      sendCommand(INTERRUPT_SIGNAL)
   } else if (timedInput) {
      event.preventDefault();
      sendCommand(event.key);
   }
});

function checkCommand() {
   let checkedValue = command.value.replace("--print-stack-trace", "").trim();
   if (checkedValue.startsWith('upload') && !checkedValue.endsWith('upload') && !checkedValue.includes("-f")) {
      warning.innerText = "Benchmark filename cannot be passed as an argument; use 'upload' without arguments."
      // we can't set size to 'auto', so the message must be single-line:
      // see https://css-tricks.com/using-css-transitions-auto-dimensions/
      warning.style.height = '1.2em';
   } else {
      warning.style.height = 0;
      warning.innerText = ""
   }
}

var started = false;
var authToken;
var authSent = false;
var benchmarkForm = undefined;
var benchmarkVersion = ""
var benchmarkName = undefined
var paging = false;
var editing = false;
var fileList = "";
var receivingFileList = false;
var downloading = false;
var downloadContent = ""

function isCommand(message, prefix) {
   return typeof message === 'string' && message.startsWith(prefix)
}

function addResultToWindow(commandResult) {
   if (!authSent && authToken) {
      sendCommand("__HYPERFOIL_AUTH_TOKEN__" + authToken);
      authSent = true;
   }
   const commandParent = command.parentNode
   command.remove();

   function addCommandBack() {
      if (commandParent) {
         commandParent.appendChild(command)
         command.focus();
      }
   }

   while (true) {
      if (typeof commandResult !== 'string') {
         break;
      } else if (commandResult.startsWith('\u001b[160D') || commandResult.startsWith('\u001b[175D') || commandResult.startsWith('\u001b[196D')) {
         // arrow up, ignore
         commandResult = commandResult.slice(6);
      } else if (commandResult.startsWith('\u001b[2K') || commandResult.startsWith('\u001b[K')) {
         commandResult = commandResult.slice(commandResult.indexOf('K') + 1);
         resultWindow.lastChild.innerHTML = ""
      } else if (commandResult.startsWith('\u001b[1A')) {
         commandResult = commandResult.slice(4);
         resultWindow.lastChild.remove()
      } else {
          break
      }
   }
   if (isCommand(commandResult, "__HYPERFOIL_UPLOAD_MAGIC__")) {
      resultWindow.appendChild(upload)
   } else if (isCommand(commandResult, PAGER_MAGIC)) {
      commandResult = commandResult.slice(PAGER_MAGIC.length);
      paging = true;
      document.getElementById('pager-content').innerHTML = commandResult;
      pager.style.visibility = 'visible'
      pager.focus()
      document.onkeydown = event => {
         event = event || window.event
         if (paging && (event.key === 'Escape' || event.key === 'q')) stopPaging();
      }
   } else if (isCommand(commandResult, EDIT_MAGIC)) {
      commandResult = commandResult.slice(EDIT_MAGIC.length);
      let lineEnd = commandResult.indexOf('\n')
      benchmarkName = commandResult.slice(0, lineEnd)
      commandResult = commandResult.slice(lineEnd + 1)
      command.remove()
      editing = true;
      editor.style.visibility = 'visible'
      window.editor.setValue(commandResult)
      window.editor.focus()
   } else if (isCommand(commandResult, BENCHMARK_FILE_LIST)) {
      fileList = commandResult.slice(BENCHMARK_FILE_LIST.length)
      receivingFileList = true
      checkFileList()
   } else if (isCommand(commandResult, DOWNLOAD_MAGIC)) {
      // The export command prints a line like:
      // __HYPERFOIL_DOWNLOAD_MAGIC__ /run/00042/stats/all/json 00042.json
      // parts[0]                     parts[1]                  parts[2]
      let parts = commandResult.split(' ')
      // Aesh or a Windows controller can end the line with \r\n: cut \r and \n from the filename.
      let filename = parts[2] ? parts[2].split(/[\r\n]/, 1)[0] : ''
      // A line without path and filename (magic echoed into the console) has nothing to download.
      if (parts[1] && filename) {
         // The console is also served at /web/: resolve against the origin, not the current path.
         download(window.location.origin + parts[1], filename)
      } else {
         // Tell the user nothing was downloaded instead of failing silently.
         let warning = document.createElement('span')
         warning.className = 'line'
         warning.style.color = 'yellow'
         warning.textContent = 'Incomplete download command: ' + commandResult.trim()
         resultWindow.appendChild(warning)
      }
      resultWindow.appendChild(command)
      command.focus();
   } else if (isCommand(commandResult, DIRECT_DOWNLOAD_MAGIC)) {
      downloading = true;
      downloadMeta = commandResult.slice(DIRECT_DOWNLOAD_MAGIC.length)
      downloadContent = undefined
   } else if (isCommand(commandResult, SESSION_START)) {
      if (started) {
         resultWindow.innerHTML += '<span class="line" style="color: yellow">Warning: Controller has been restarted.</span><span class="line"></span>'
         command.value = ''
      } else {
         started = true;
      }
   } else if (isCommand(commandResult, NOTIFICATION)) {
      const notification = commandResult.slice(NOTIFICATION.length)
      const titleEnd = notification.indexOf('\n')
      let title = 'Hyperfoil'
      let body = notification
      if (titleEnd >= 0) {
         title = notification.slice(0, titleEnd)
         body = notification.slice(titleEnd + 1)
      }
      new Notification(title, {
         body,
         icon: '/favicon.ico',
         requireInteraction: true,
      })
      addCommandBack()
      blinkTitle()
   } else if (isCommand(commandResult, TIMED_INPUT)) {
      timedInput = true
      addCommandBack()
   } else if (isCommand(commandResult, TIMED_INPUT_OFF)) {
      timedInput = false
      addCommandBack()
   } else if (paging) {
      document.getElementById('pager-content').innerHTML += commandResult;
   } else if (editing) {
      window.editor.setValue(window.editor.getValue() + commandResult)
   } else if (receivingFileList) {
      fileList += commandResult
      checkFileList()
   } else if (downloading) {
      if (typeof commandResult === 'string') {
         let endIndex = commandResult.indexOf(DIRECT_DOWNLOAD_END)
         if (endIndex >= 0) {
            downloadMeta += commandResult.slice(0, endIndex)
            let lineEnd = downloadMeta.indexOf('\n')
            let downloadFilename = downloadMeta.slice(0, lineEnd)
            download(window.URL.createObjectURL(downloadContent), downloadFilename)
            downloadMeta = undefined
            downloadContent = undefined
            downloading = false
            addResultToWindow(commandResult.slice(endIndex + DIRECT_DOWNLOAD_END.length))
         } else {
            downloadMeta += commandResult
         }
      } else if (commandResult instanceof Blob) {
         downloadContent = commandResult;
      }
   } else if (isCommand(commandResult, LOAD_FILE)) {
      let file = commandResult.slice(LOAD_FILE.length)
      addFileRequest(file.trim())
   } else {
      let output = commandResult
      let html = ""
      let rawIndex = output.indexOf(RAW_HTML_START)
      while (rawIndex >= 0) {
         html += ansiUp.ansi_to_html(output.slice(0, rawIndex))
         const endIndex = output.indexOf(RAW_HTML_END, rawIndex)
         html += output.slice(rawIndex + RAW_HTML_START.length, endIndex)
         output = output.slice(endIndex + RAW_HTML_END.length)
         rawIndex = output.indexOf(RAW_HTML_START)
      }
      html += ansiUp.ansi_to_html(output)
      const lines = html.split('\n')
      var firstLine = 0;
      var lastLine = resultWindow.lastChild
      // when last node is text, it's a newline
      if (lastLine && lastLine.nodeType !== Node.TEXT_NODE) {
         if (lastLine.lastChild && lastLine.lastChild.innerText !== PROMPT) {
            lastLine.lastChild.innerText += lines[0];
         } else {
            lastLine.innerHTML += lines[0];
         }
         firstLine = 1;
      }
      wrapTextNodes(lastLine)
      for (var i = firstLine; i < lines.length; ++i) {
         lastLine = document.createElement("span")
         lastLine.classList.add("line")
         lastLine.innerHTML = lines[i]
         wrapTextNodes(lastLine)
         resultWindow.appendChild(lastLine)
      }
      lastLine.appendChild(command)
      command.focus();
   }
}

function wrapTextNodes(element) {
   if (!element) {
      return
   }
   for (var i = 0; i < element.childNodes.length; i++) {
      var node = element.childNodes[i];
      if (node.nodeType === Node.TEXT_NODE) {
         var wrappingNode = document.createElement("span")
         wrappingNode.innerText = node.nodeValue;
         element.replaceChild(wrappingNode, node);
      }
   }
}

function defaultKeyDown(event) {
   if (upload.parentNode && event.key === "Escape") {
      upload.remove();
      sendCommand(INTERRUPT_SIGNAL);
   }
   if (!event.ctrlKey && !event.altKey && event.key !== "Control") {
      command.focus();
   }
}

function download(url, filename) {
   const a = document.createElement('a');
   a.href = url;
   a.download = filename;
   a.click();
}

function sendBenchmarkForFiles() {
   benchmarkForm = new FormData()
   benchmarkVersion = ""
   const benchmark = document.getElementById('upload-benchmark').files[0]
   benchmarkForm.append('benchmark', benchmark)
   benchmark.text().then(content => sendEdits(content))
   upload.remove()
}

function sendBenchmarkUrl() {
   const url = document.getElementById("upload-url").value
   sendCommand(UPLOAD_URL + url)
   upload.remove()
   resultWindow.appendChild(command)
   command.focus();
}

function stopPaging() {
   document.getElementById('pager-content').innerHTML = ""
   pager.style.visibility = 'hidden'
   paging = false
   document.onkeydown = event => defaultKeyDown(event)
   sendCommand(INTERRUPT_SIGNAL)
}

function saveEdits() {
   editing = false;
   let editedBenchmark = window.editor.getValue()
   benchmarkForm = new FormData()
   benchmarkForm.append('benchmark', new Blob([editedBenchmark]), "benchmark.hf.yaml")
   sendEdits(editedBenchmark)
   window.editor.setValue("");
   editor.style.visibility = 'hidden'
}

function sendEdits(benchmark) {
   sendCommand('__HYPERFOIL_EDITS_BEGIN__\n')
   sendCommand(benchmark)
   sendCommand('__HYPERFOIL_EDITS_END__\n')
}

function checkFileList() {
   let endOfFiles = fileList.indexOf('__HYPERFOIL_BENCHMARK_END_OF_FILES__\n')
   if (endOfFiles < 0) {
      return
   }
   let lines = fileList.slice(0, endOfFiles).split('\n')
   receivingFileList = false
   fileList = "";

   let benchmark = lines[0]
   benchmarkVersion = lines[1]
   if (addUploadFiles(lines.slice(2))) {
      uploadBenchmark()
   }
}

function addUploadFiles(files) {
   let uploadEntries = document.createElement('div')
   uploadEntries.id = "upload-entries"
   resultWindow.appendChild(uploadEntries)
   var numFiles = 0;
   for (var i = 0; i < files.length; ++i) {
      if (files[i] === "") continue;
      ++numFiles
      uploadEntries.innerHTML += `<label class="hfbutton" style="margin: 2px 0 2px 0">
          <input class="hidden-upload" type="file" onchange="addUploadFile('${files[i]}', this)">
          ${files[i]}: <span id="filename">(not uploading)</span>
      </label>\n`
   }
   if (numFiles > 0) {
      uploadEntries.innerHTML += '<input type="button" class="hfbutton" value="Upload" onclick="uploadBenchmark()" />'
      return false
   }
   return true;
}

function addUploadFile(name, fileInput) {
   benchmarkForm.delete(name)
   benchmarkForm.append(name, fileInput.files[0], name)
   let siblings = fileInput.parentNode.childNodes
   for (var i = 0; i < siblings.length; ++i) {
      if (siblings[i].id === "filename") {
          siblings[i].innerHTML = fileInput.files[0].name
          break
      }
   }
}

function addFileRequest(file) {
   let fileRequest = document.createElement('div')
   fileRequest.id = "file-request"
   resultWindow.appendChild(fileRequest)
   fileRequest.innerHTML += `<label class="hfbutton" style="margin: 2px 0 2px 0">
       <input class="hidden-upload" type="file" onchange="sendFile('${file}', this)">
       Upload file ${file}
   </label>&nbsp;<input type="button" class="hfbutton" value="Cancel upload" onclick="this.parentNode.remove(); sendCommand(INTERRUPT_SIGNAL)" />`
}

function sendFile(name, fileInput) {
   benchmarkForm.append(name, fileInput.files[0], name)
   sendCommand("__HYPERFOIL_FILE_TRANSFER__" + fileInput.files[0].size)
   // for some reason we need to chunk the file - otherwise it wouldn't be delivered at all
   for (var offset = 0; offset < fileInput.files[0].size; ) {
      let chunk = Math.min(fileInput.files[0].size, 65535)
      socket.send(fileInput.files[0].slice(offset, offset + chunk))
      offset += chunk
   }
   fileInput.parentNode.parentNode.remove()
}

function uploadBenchmark() {
   var headers = {};
   if (benchmarkVersion && benchmarkVersion !== "") {
      headers["if-match"] = benchmarkVersion;
   }
   resultWindow.innerHTML += "Uploading... "
   return fetch(window.location + "/benchmark?storedFilesBenchmark=" + benchmarkName, {
      method: 'POST',
      headers: Object.assign(headers, { Authorization: 'Bearer ' + authToken }),
      body: benchmarkForm,
   }).then(res => {
      if (res.ok) {
          resultWindow.innerHTML += " done.\n"
          const location = res.headers.get('Location')
          const name = location.slice(location.lastIndexOf('/') + 1)
          sendCommand("__HYPERFOIL_SET_BENCHMARK__" + name)
      } else {
          return res.text().then(error => {
              resultWindow.innerHTML += '\n<span style="color: red">' + error + '</span>\n'
          })
      }
   }, error => {
      resultWindow.innerHTML += error
   }).finally(() => {
      benchmarkForm = undefined
      benchmarkVersion = ""
      benchmarkName = undefined
      document.getElementById("upload-entries").remove()
      sendCommand(INTERRUPT_SIGNAL)
   })
}


function cancelEdits() {
   editing = false;
   window.editor.setValue("");
   editor.style.visibility = 'hidden'
   resultWindow.appendChild(command)
   command.focus();
   sendCommand(INTERRUPT_SIGNAL)
}

function resizeFrame(self) {
   self.style.height = self.contentWindow.document.documentElement.scrollHeight + "px";
   setTimeout(() => window.scrollTo(0, document.body.scrollHeight), 100)
}

function togglePlot(self) {
   const plot = self.previousSibling;
   if (self.textContent === 'Collapse') {
      plot.style.maxHeight = self.offsetHeight
      plot.style.opacity = '50%'
      self.textContent = 'Expand'
   } else {
      plot.style.maxHeight = 'unset'
      plot.style.opacity = '100%'
      self.textContent = 'Collapse'
   }
}

const isInsecureContext = window.location.protocol === 'http:' && window.location.hostname !== 'localhost' && window.location.hostname !== '127.0.0.1'
if (Notification.permission === 'granted' || isInsecureContext) {
   document.getElementById('notifications').remove()
}

function requestNotifications() {
   Notification.requestPermission().then(permission => {
      if (permission === 'granted') {
         sendCommand(SEND_NOTIFICATIONS)
      }
      document.getElementById('notifications').remove()
   })
}

function blinkTitle() {
   if (window.blinkTitleHandler) {
      clearInterval(window.blinkTitleHandler)
   }
   if (!document.hidden) {
      return
   }
   window.blinkTitleHandler = setInterval(() => {
      if (document.title === '( ) WebCLI') {
         document.title = '(!) WebCLI'
      } else {
         document.title = '( ) WebCLI'
      }
   } , 1000)
   document.addEventListener('visibilitychange', () => {
      if (!document.hidden) {
         clearInterval(window.blinkTitleHandler)
         document.title = 'WebCLI'
      }
   })
}

function pasteUrl(element) {
   if (!element.value && text && (text.startsWith("http://") || text.startsWith("https://"))) {
      element.focus()
      document.execCommand("paste")
   } else {
      element.select()
   }
}