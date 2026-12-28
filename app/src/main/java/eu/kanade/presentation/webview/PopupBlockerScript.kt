package eu.kanade.presentation.webview

import org.json.JSONObject

/** Suggestions only: the native onCreateWindow gate is the policy authority. */
internal object PopupBlockerScript {
    const val TRANSPORT = "__nekoriPopupSuggestion"
    const val STATE = "__nekoriPopupStrict"

    fun install(session: String) = SOURCE.replace("__SESSION__", JSONObject.quote(session))

    fun cleanup(session: String) = "window.$STATE?.session === ${JSONObject.quote(session)} && window.$STATE.restore()"

    // Exported as one literal so the exact shipped hook is exercised by the Node regression suite.
    private const val SOURCE = """
        (() => {
          if (window !== window.top || !/^https?:$/.test(location.protocol)) return;
          const session = __SESSION__;
          const key = '__nekoriPopupStrict';
          if (window[key]?.session === session) return;
          window[key]?.restore();
          const original = window.open;
          const documentId = String(Date.now()) + ':' + String(Math.random());
          const destination = value => {
            if (typeof value !== 'string' || !value.trim()) return null;
            try {
              const url = new URL(value, document.baseURI);
              return /^https?:$/.test(url.protocol) && !url.username && !url.password ? url.href : null;
            } catch (_) { return null; }
          };
          const suggest = value => {
            const url = destination(value);
            if (!url || window[key]?.session !== session) return;
            window.__nekoriPopupSuggestion?.postMessage(JSON.stringify({session, documentId, url, page: location.href}));
          };
          const opensNew = target => target == null || target === '' || String(target).toLowerCase() === '_blank';
          function open(url, target, features) {
            if (opensNew(target)) suggest(url);
            return original.apply(this, arguments);
          }
          const click = event => {
            if (!event.isTrusted || event.button !== 0) return;
            const anchor = event.composedPath().find(node => node instanceof HTMLAnchorElement);
            if (!anchor || anchor.hasAttribute('download')) return;
            const target = anchor.getAttribute('target') ?? document.querySelector('base[target]')?.getAttribute('target');
            if (String(target).toLowerCase() !== '_blank') return;
            const url = anchor.href;
            queueMicrotask(() => { if (!event.defaultPrevented) suggest(url); });
          };
          const restore = () => {
            if (window.open === open) window.open = original;
            document.removeEventListener('click', click, true);
            if (window[key]?.session === session) delete window[key];
          };
          window[key] = {session, documentId, restore};
          window.open = open;
          document.addEventListener('click', click, true);
        })();
    """
}
