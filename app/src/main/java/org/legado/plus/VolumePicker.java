// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.AlertDialog;
import android.widget.ArrayAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.PopupMenu;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Set;
import static org.legado.plus.Page.*;

/** A filtered view of the temporary, in-page selection. No link requests here. */
final class VolumePicker {
    private final CatalogActivity page;
    private final VolumeSelection selection;
    private final String[] titles;
    private final boolean truncated;
    private final TextView title,summary;
    private final ArrayList<Integer> indices=new ArrayList<>();
    private String kind=VolumeSelection.ALL_KINDS, format=VolumeSelection.ALL_FORMATS;
    private AlertDialog dialog;
    private PopupMenu menu;

    VolumePicker(CatalogActivity page,VolumeSelection selection,String[] titles,boolean truncated) {
        this.page=page;
        this.selection=selection;
        this.titles=titles;
        this.truncated=truncated;
        title=page.label("",19,INK,true);
        summary=page.label("",13,SUB,false);
    }

    LinearLayout header() {
        LinearLayout header=page.column();
        header.setPadding(page.dp(20),page.dp(16),page.dp(20),page.dp(8));
        header.addView(title);
        boolean kinds=selection.kinds.size()>1, formats=selection.formats.size()>1;
        if(kinds || formats) {
            LinearLayout row=page.row();
            page.gap(header,10);
            header.addView(row);
            if(kinds) filterButton(row,VolumeSelection.ALL_KINDS,selection.kinds);
            if(kinds && formats) page.gap(row,8);
            if(formats) filterButton(row,VolumeSelection.ALL_FORMATS,selection.formats);
            page.gap(header,6);
            header.addView(summary);
        }
        return header;
    }

    private void filterButton(LinearLayout row,String all,Set<String> values) {
        TextView button=page.button(all+" ▾",false,null);
        button.setContentDescription(all);
        button.setPadding(page.dp(4),0,page.dp(4),0);
        page.add(row,button,0,AUTO,1);
        button.setOnClickListener(v->{
            menu=new PopupMenu(page,button);
            menu.getMenu().add(all);
            for(String value:values) menu.getMenu().add(value);
            menu.setOnMenuItemClickListener(item->{
                String value=item.getTitle().toString();
                if(all.equals(VolumeSelection.ALL_KINDS)) kind=value;
                else format=value;
                button.setText(value+" ▾");
                button.setContentDescription(value);
                populate();
                return true;
            });
            menu.setOnDismissListener(p->menu=null);
            menu.show();
        });
    }

    void bind(AlertDialog dialog) {
        this.dialog=dialog;
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v->{
            selection.toggle();
            render();
        });
        ListView list=dialog.getListView();
        list.setOnItemClickListener((parent,v,i,id)->{
            if(!selection.select(indices.get(i),list.isItemChecked(i))) {
                list.setItemChecked(i,false);
                page.message("已达到本批上限，请先取消部分勾选");
            }
            update();
        });
        list.addOnAttachStateChangeListener(new android.view.View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(android.view.View v) {}
            @Override public void onViewDetachedFromWindow(android.view.View v) {
                if(menu!=null) menu.dismiss();
            }
        });
        populate();
    }

    private void populate() {
        selection.filter(kind,format);
        indices.clear();
        ArrayList<String> shown=new ArrayList<>();
        for(int i=0;i<titles.length;i++) if(selection.visible(i)) {
            indices.add(i);
            shown.add(titles[i]);
        }
        dialog.getListView().setAdapter(new ArrayAdapter<>(dialog.getContext(),
                android.R.layout.simple_list_item_multiple_choice,shown));
        render();
    }

    private void render() {
        ListView list=dialog.getListView();
        list.clearChoices();
        for(int i=0;i<indices.size();i++)
            if(selection.chosen(indices.get(i))) list.setItemChecked(i,true);
        list.invalidateViews();
        update();
    }

    private void update() {
        title.setText("已选 "+selection.total()+" / "+selection.size()+" 卷"+(truncated?"（部分）":""));
        summary.setText(selection.shown()==0?"没有匹配的分卷，请切换筛选条件":
                "当前 "+selection.shown()+" 卷 · 已选 "+selection.selectedHere()+" 卷");
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(selection.total()>0);
        var toggle=dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
        toggle.setText(selection.action());
        toggle.setEnabled(selection.canToggle());
    }
}
