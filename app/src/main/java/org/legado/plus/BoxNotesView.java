// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.AlertDialog;
import android.text.InputFilter;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.util.List;

import static org.legado.plus.Page.*;

/** Filters operate solely on the last complete response for this device. */
final class BoxNotesView {
    private final BoxReadingActivity host;
    private final LinearLayout body;
    private static final String[] KINDS = {"全部", "笔记", "划线"};
    private BoxNotes snapshot;
    private String bookId = "", bookTitle = "", query = "";
    private boolean wide, stale;
    private ListView list;
    private int kind;

    BoxNotesView(BoxReadingActivity host, LinearLayout body, boolean wide) {
        this.host = host;
        this.body = body;
        this.wide = wide;
    }

    void resize(boolean wide) {
        this.wide = wide;
        int first = list == null ? 0 : list.getFirstVisiblePosition();
        render();
        if (list != null) list.setSelection(first);
    }

    void refreshFailed() {
        stale = true;
        host.info("未能刷新，仍显示上次读取的笔记");
    }

    void show(BoxNotes data) {
        snapshot = data;
        stale = false;
        if (data.scope != null) {
            bookId = data.scope.id();
            bookTitle = data.scope.caption();
        }
        for (BoxNotes.Book book : data.books)
            if (book.id().equals(bookId)) bookTitle = book.caption();
        render();
    }

    private TextView choice(String title, Runnable click) {
        TextView button = host.button(title, false, click);
        button.setSingleLine();
        button.setEllipsize(TextUtils.TruncateAt.END);
        button.setPadding(host.dp(8), 0, host.dp(8), 0);
        return button;
    }

    private void render() {
        List<BoxNotes.Item> rows = snapshot.filter(bookId, KINDS[kind], query);
        host.info(rows.size() + " 条" + (stale ? "  ·  上次读取" : query.isEmpty() ? "" : "  ·  搜索结果"));
        body.removeAllViews();
        list = null;
        LinearLayout bar = host.row();
        TextView book = snapshot.scope == null ? choice(bookId.isEmpty() ? "全部书籍" : bookTitle, this::chooseBook)
                : host.line(bookTitle, 15, INK, true);
        book.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        host.add(bar, book, 0, AUTO, 1);
        host.gap(bar, 6);
        bar.addView(choice(kind == 0 ? "全部类型" : KINDS[kind], this::chooseKind));
        host.gap(bar, 6);
        TextView export = host.button("导出", true, () -> export(rows));
        export.setEnabled(!rows.isEmpty());
        if (rows.isEmpty()) export.setAlpha(.4f);
        bar.addView(export);
        body.addView(bar);
        if (!query.isEmpty()) {
            LinearLayout search = host.row();
            TextView text = host.line("「" + query + "」", 15, GREEN, true);
            host.action(text, null, this::search);
            host.add(search, text, 0, host.dp(44), 1);
            TextView clear = host.button("清除搜索", false, () -> { query = ""; render(); });
            clear.setBackgroundColor(PAPER);
            search.addView(clear);
            if (wide) bar.addView(search, 1, new LinearLayout.LayoutParams(0, AUTO, 1));
            else body.addView(search);
        }
        if (rows.isEmpty()) {
            host.gap(body, 20);
            body.addView(host.label(snapshot.items.isEmpty() && snapshot.scope == null ? "设备上还没有笔记或划线"
                    : !bookId.isEmpty() && query.isEmpty() && kind == 0 ? "这本书还没有笔记或划线"
                    : "没有匹配的记录，试试其他关键词或筛选条件", 15, SUB, false));
            return;
        }
        list = new ListView(host);
        list.setDivider(null);
        list.setAdapter(new BaseAdapter() {
            @Override public int getCount() { return rows.size(); }
            @Override public BoxNotes.Item getItem(int index) { return rows.get(index); }
            @Override public long getItemId(int index) { return index; }
            @Override public View getView(int index, View old, ViewGroup parent) {
                BoxNotes.Item item = getItem(index);
                String title = item.book().title();
                if (!item.chapter().isEmpty())
                    title = bookId.isEmpty() ? title + "  ·  " + item.chapter() : item.chapter();
                return host.entry(title, item.detail(), item.kind(), () -> detail(item));
            }
        });
        host.add(body, list, FULL, 0, 1);
    }

    private void chooseBook() {
        if (!host.canUse(this)) return;
        List<BoxNotes.Book> choices = snapshot.books;
        String[] titles = new String[choices.size() + 1];
        titles[0] = "全部书籍";
        int current = bookId.isEmpty() ? 0 : -1;
        for (int i = 1; i < titles.length; i++) {
            BoxNotes.Book book = choices.get(i - 1);
            titles[i] = book.caption();
            if (book.id().equals(bookId)) current = i;
        }
        new AlertDialog.Builder(host).setTitle("有笔记或划线的书")
                .setSingleChoiceItems(titles, current, (d, index) -> {
                    bookId = index == 0 ? "" : choices.get(index - 1).id();
                    bookTitle = titles[index];
                    d.dismiss();
                    render();
                }).setNegativeButton("取消", null).show();
    }

    private void chooseKind() {
        if (!host.canUse(this)) return;
        new AlertDialog.Builder(host).setTitle("记录类型")
                .setSingleChoiceItems(KINDS, kind, (d, index) -> {
                    kind = index;
                    d.dismiss();
                    render();
                }).setNegativeButton("取消", null).show();
    }

    void search() {
        if (!host.canUse(this)) return;
        EditText input = new EditText(host);
        input.setSingleLine();
        input.setHint("书名、作者、章节、摘录或笔记");
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(128)});
        input.setText(query);
        input.selectAll();
        input.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        int pad = host.dp(20);
        LinearLayout field = host.column();
        field.setPadding(pad, host.dp(8), pad, 0);
        field.addView(input);
        AlertDialog dialog = new AlertDialog.Builder(host).setTitle("搜索笔记")
                .setView(field)
                .setPositiveButton("搜索", (d, i) -> { query = input.getText().toString().trim(); render(); })
                .setNegativeButton("取消", null).create();
        input.setOnEditorActionListener((v, id, event) -> {
            if (id != EditorInfo.IME_ACTION_SEARCH) return false;
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            return true;
        });
        input.requestFocus();
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        dialog.show();
    }

    private void detail(BoxNotes.Item item) {
        if (!host.canUse(this)) return;
        String chapter = item.chapter().isEmpty() ? "" : item.chapter() + "\n\n";
        AlertDialog.Builder builder = new AlertDialog.Builder(host).setTitle(item.book().caption())
                .setMessage(chapter + item.detail()).setPositiveButton("关闭", null);
        if (bookId.isEmpty()) builder.setNeutralButton("只看这本书", (d, i) -> {
            bookId = item.book().id();
            bookTitle = item.book().caption();
            render();
        });
        TextView text = builder.show().findViewById(android.R.id.message);
        if (text != null) text.setTextIsSelectable(true);
    }

    private void export(List<BoxNotes.Item> rows) {
        if (!host.canUse(this)) return;
        new AlertDialog.Builder(host).setTitle("导出当前结果 · " + rows.size() + " 条")
                .setItems(new String[]{"Markdown", "TXT"}, (d, i) -> {
                    if (!ExportPanel.deviceNotes(host, new BoxNotes.Export(rows, i == 0)))
                        host.message("暂时无法导出，请稍后再试");
                }).setNegativeButton("取消", null).show();
    }
}
