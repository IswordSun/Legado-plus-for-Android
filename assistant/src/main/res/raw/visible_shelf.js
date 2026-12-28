// On explicit request, list first-party references in the rendered document.
// No navigation, frame access, storage, form values or book text.
(() => {
    const skip = 'form,input,textarea,[contenteditable],iframe,template,nav,footer,aside,' +
        '[hidden],[aria-hidden=true],[role=dialog],[role=menu]';
    function shown(el) {
        if (!el || el.closest(skip) || !el.getClientRects().length) return false;
        for (let p = el; p; p = p.parentElement) {
            const s = getComputedStyle(p);
            if (s.display === 'none' || s.visibility !== 'visible' || +s.opacity === 0) return false;
        }
        return true;
    }
    function id(link, reader) {
        try {
            const url = new URL(link, location.href);
            if (url.origin !== location.origin || url.username || url.password) return '';
            const m = (reader ? /^\/reader\/([0-9]{1,24})\/?$/ : /^\/page\/([0-9]{1,24})\/?$/).exec(url.pathname);
            return m ? m[1] : '';
        } catch (_) { return ''; }
    }
    const books = new Map();
    const here = id(location.href, true);
    const detail = id(location.href, false);
    function add(bookId, name, chapterId) {
        const title = name.replace(/\s+/g,' ').trim().replace(/^《(.+)》$/, '$1');
        if (!title || title.length > 96 || title.includes('://') || !bookId ||
            (detail && detail !== bookId) || books.size >= 64) return;
        const last = books.get(bookId);
        if (last && last.chapterId && chapterId && last.chapterId !== chapterId)
            last.conflict = true;
        if (!last || (!last.chapterId && chapterId)) books.set(bookId,{bookId, title, chapterId});
    }
    if (detail) {
        // Single-page sites can keep a previous view (including its h1)
        // mounted but hidden. Only use the current, unambiguous heading.
        const headings = Array.prototype.slice.call(document.querySelectorAll('h1'),0,64)
            .filter(h => shown(h) && h.innerText.trim());
        if (headings.length === 1) add(detail, headings[0].innerText, '');
    }
    for (const a of Array.prototype.slice.call(document.links,0,1600)) {
        const bookId=id(a.href, false);
        if (!bookId || !shown(a)) continue;
        const name = a.innerText.trim().split('\n')[0];
        let chapterId='';
        // Never infer progress from a catalogue link, the first unread
        // chapter or the position of the row in the page.
        const card = a.closest('li,tr,article,[role=listitem],.book-item,.shelf-item,[data-book-id]');
        if (!here && card) {
            const links = Array.from(card.querySelectorAll('a[href]')).slice(0,64);
            const resumes = links.filter(l => id(l.href, true) && shown(l) &&
                /^(继续阅读|上次阅读|读到|已读至|上次读到)/.test(l.innerText.trim()));
            if (resumes.length === 1 && !links.some(l => id(l.href,false) && id(l.href,false)!==bookId))
                chapterId=id(resumes[0].href,true);
        }
        if (here && !a.closest('header,.reader-header,.reader-crumb,.breadcrumb,[itemprop=isPartOf]')) continue;
        add(bookId, name, here || chapterId);
    }
    if (here && books.size !== 1) return [];
    return Array.from(books.values(), b => ({title:b.title, bookId:b.bookId,
        chapterId:b.conflict ? '' : b.chapterId}));
})()
