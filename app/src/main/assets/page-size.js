/*
 * The size of Li'Server's page in Lolflix (hold OK on the page). The same trick as Loltab's page size: a WebView fits every page to
 * the screen's width, so shrinking what is on it is undone right away. The page gets a wider area to lay itself out in instead
 * (50 %: twice as wide), the way browsers zoom, and the WebView fits that to the screen. SIZE is filled in by the app.
 */
(function (z) {
	'use strict';
	var MARK = 'data-lolflix-size';
	z = Math.max(40, Math.min(200, Number(z) || 100));
	window.__lolflixSize = z;
	function want() {
		var ms = document.querySelectorAll('meta[name="viewport" i]');
		var content = null;
		for (var i = 0; i < ms.length; i++) if (!ms[i].hasAttribute(MARK)) content = ms[i].getAttribute('content') || '';
		var m = /(?:^|[,;\s])width\s*=\s*([^,;\s]+)/i.exec(content || '');
		var base = content === null ? 980 : m && parseFloat(m[1]) > 0 ? parseFloat(m[1]) : screen.width;
		var w = Math.max(120, Math.round((base * 100) / z));
		var keep = String(content || '').split(/[,;]/).map(function (p) { return p.trim(); })
			.filter(function (p) { return p && !/^(width|initial-scale|minimum-scale|maximum-scale)\s*=/i.test(p); });
		return ['width=' + w, 'initial-scale=' + Math.round((screen.width / w) * 1000) / 1000].concat(keep).join(', ');
	}
	function apply() {
		if (!document.head) return;
		var own = document.querySelector('meta[' + MARK + ']');
		if (window.__lolflixSize === 100 && !own) return;
		var c = want();
		var ms = document.querySelectorAll('meta[name="viewport" i]');
		if (own && own.getAttribute('content') === c && own === ms[ms.length - 1]) return;
		if (own) own.parentNode.removeChild(own); // the newest one counts: ours goes in again, after the page's
		own = document.createElement('meta');
		own.setAttribute('name', 'viewport');
		own.setAttribute(MARK, String(z));
		own.setAttribute('content', c);
		document.head.appendChild(own);
	}
	apply();
	return z;
})(/*SIZE*/ 100);
