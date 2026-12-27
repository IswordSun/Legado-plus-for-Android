// Called on a user tap in the top document only. Never follow links or
// access credentials, frames, form values or site storage.
(() => {
    const skip = 'form,input,select,textarea,button,nav,footer,aside,script,style,template,' +
        'iframe,noscript,[contenteditable],[hidden],[aria-hidden="true"],[role="navigation"],' +
        '[role="dialog"],[role="alert"],[role="menu"]';
    const forms = 'form,input,select,textarea,[contenteditable]';
    const headings = 'h1,h2,[role="heading"],.chapter-title,.reader-title';
    const chapter = '[itemprop="articleBody"],.chapter-content,#chapter-content,.reader-content';
    function shown(element) {
        if (!element || element.closest(skip)) return false;
        const box = element.getBoundingClientRect();
        if (!box.width || !box.height || box.right <= 0 || box.left >= innerWidth ||
                box.bottom + scrollY <= 0) return false;
        for (let p = element; p; p = p.parentElement) {
            const css = getComputedStyle(p);
            if (css.display === 'none' || css.visibility !== 'visible' || Number(css.opacity) === 0 ||
                    css.contentVisibility === 'hidden') return false;
        }
        return true;
    }
    function visibleText(element, blocks) {
        if (!shown(element)) return '';
        const walker = document.createTreeWalker(element,
            NodeFilter.SHOW_TEXT | NodeFilter.SHOW_ELEMENT, {
                acceptNode(node) {
                    if (node.nodeType === 3 || node.tagName === 'BR') return NodeFilter.FILTER_ACCEPT;
                    if ((blocks && node.matches(headings + ',a,header')) || !shown(node))
                        return NodeFilter.FILTER_REJECT;
                    return NodeFilter.FILTER_ACCEPT;
                }
            });
        let value = '', count = 0, parent;
        while (walker.nextNode()) {
            if (++count > 12000) return null;
            const node = walker.currentNode;
            if (node.nodeType === 3) {
                const container = node.parentElement.closest('p,div,section,li');
                if (parent && container !== parent) value += '\n';
                parent = container;
                value += node.nodeValue.replace(/[\s\x00-\x1f\x7f-\x9f]+/g, ' ');
            } else if (node.tagName === 'BR') value += '\n';
            if (value.length > 81920) return null;
        }
        return value.trim().replace(/ *\n[ \n]*/g, '\n');
    }
    // Prefer an explicit chapter. A generic page needs one unambiguous
    // article/main with a heading and paragraphs. Never fall back to body.
    const find = query => Array.from(document.querySelectorAll(query)).filter(shown);
    // Nested reader-content > chapter-content describes a single chapter.
    // Adjacent chapters stay ambiguous and need a single-chapter page.
    const parts = find(chapter).filter(part =>
        !Array.from(part.querySelectorAll(chapter)).some(shown));
    const articles = parts.length ? parts : find('article,[role="article"]');
    const choices = articles.length ? articles : find('main,[role="main"]');
    if (choices.length !== 1) return null;
    const root = choices[0];
    if (root.querySelector(forms)) return null;
    let heading = Array.from(root.querySelectorAll(headings)).find(shown);
    if (!heading && parts.length) {
        const siblings = find(headings);
        if (siblings.length === 1) heading = siblings[0];
    }
    const title = visibleText(heading, false);
    if (!title || title.includes('\n')) return null;
    if (parts.length) {
        const text = visibleText(root, true);
        return text === null ? {oversize:true} : text ? {title,text} : null;
    }
    const lines = [];
    let total = 0;
    for (const p of root.querySelectorAll('p')) {
        const line = visibleText(p, false);
        if (line === null || (total += line.length) > 81920) return {oversize:true};
        if (line) lines.push(line);
    }
    return lines.length ? {title, text:lines.join('\n')} : null;
})()
