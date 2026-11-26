/** srcdoc 始终先声明限制，再解析模型给出的 HTML。iframe 还必须只启用 allow-scripts。 */
export function buildPreviewDocument(source) {
  const policy = [
    "default-src 'none'", "script-src 'unsafe-inline'", "style-src 'unsafe-inline'",
    'img-src data: blob:', 'media-src data: blob:', 'font-src data:',
    "connect-src 'none'", "frame-src 'none'", "object-src 'none'",
    "base-uri 'none'", "form-action 'none'",
  ].join('; ')
  const diagnostics = `<script>addEventListener('error',function(e){parent.postMessage({type:'ray-preview-error',message:String(e.message||'脚本运行失败').slice(0,200)},'*')});addEventListener('unhandledrejection',function(){parent.postMessage({type:'ray-preview-error',message:'脚本异步执行失败'},'*')});<\/script>`
  return `<!doctype html><meta http-equiv="Content-Security-Policy" content="${policy}"><meta name="viewport" content="width=device-width, initial-scale=1"><meta name="referrer" content="no-referrer">${diagnostics}\n${source}`
}
