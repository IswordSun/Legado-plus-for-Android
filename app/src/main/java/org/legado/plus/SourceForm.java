// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.*;
import android.text.*;
import android.view.*;
import android.view.inputmethod.*;
import android.widget.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import org.json.*;
import static org.legado.plus.Page.*;

/** Native loginUi controls. No HTML, script text or executable action comes
 * back from a widget. Cancelling or rotating destroys the transient attempt. */
final class SourceForm {
    private final SourceLoginActivity p;
    private final LinearLayout fields;
    private final ScrollView scroll;
    private final TextView status,host;
    private final SourceRule rule;
    private final String owner;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final ExecutorService worker=Executors.newSingleThreadExecutor(r->new Thread(r,"source-form"));
    private final Map<String,Supplier<String>> values=new LinkedHashMap<>();
    private final List<EditText> inputs=new ArrayList<>();
    private FormLogin login;
    private int step,run;
    private boolean closed,busy;
    private AlertDialog choices;
    private final Runnable timeout=()->fail("登录请求超时，请稍后重试");

    SourceForm(SourceLoginActivity p,LinearLayout root,TextView status,TextView host,SourceRule rule,String owner) {
        this.p=p; this.status=status; this.host=host; this.rule=rule; this.owner=owner;
        scroll=new ScrollView(p);
        scroll.setSaveEnabled(false);
        scroll.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        scroll.setOnApplyWindowInsetsListener((v,i)->{
            if(Build.VERSION.SDK_INT>=30) {
                int extra=i.getInsets(WindowInsets.Type.ime()).bottom-i.getInsets(WindowInsets.Type.systemBars()).bottom;
                v.setPadding(0,0,0,Math.max(0,extra));
            }
            return i;
        });
        fields=p.column();
        fields.setPadding(p.dp(22),p.dp(22),p.dp(22),p.dp(32));
        scroll.addView(fields,FULL,AUTO);
        p.add(root,scroll,FULL,0,1);
        start();
    }

    private void start() {
        login=new FormLogin(p,rule,owner);
        advance(null);
    }
    private void clear() {
        if(choices!=null) { choices.dismiss(); choices=null; }
        for(EditText input:inputs) input.setText("");
        values.clear();
        inputs.clear();
        fields.removeAllViews();
    }
    void close() {
        closed=true;
        ++run;
        main.removeCallbacks(timeout);
        if(login!=null) login.close();
        worker.shutdownNow();
        clear();
    }
    private void fail(String hint) {
        if(closed || p.isFinishing()) return;
        main.removeCallbacks(timeout);
        ++run;
        login.close();
        busy=false;
        clear();
        status.setText("本次登录未保存");
        fields.addView(p.label(hint,16,INK,false));
        p.gap(fields,18);
        fields.addView(p.button("重新尝试",true,this::start));
    }
    private void advance(JSONObject answer) {
        if(busy || closed) return;
        busy=true;
        int turn=++run;
        FormLogin active=login;
        clear();
        status.setText(answer==null?"正在读取书源表单…":"正在等待书源确认…");
        ProgressBar progress=new ProgressBar(p);
        fields.addView(progress,FULL,p.dp(42));
        main.postDelayed(timeout,answer==null?10000:35000);
        worker.execute(()->{
            try {
                JSONObject event=active.advance(answer);
                main.post(()->{
                    if(closed || turn!=run || p.isFinishing()) return;
                    main.removeCallbacks(timeout);
                    busy=false;
                    try {
                        switch(event.getString("op")) {
                            case "form": host.setText(active.site()); display(event); break;
                            case "prompt": verify(); break;
                            case "close": p.finish(); break;
                            case "complete":
                                active.commit();
                                p.setResult(Activity.RESULT_OK);
                                p.message("已在本机保存登录状态");
                                p.finish();
                                break;
                            default: fail("无法读取登录表单");
                        }
                    } catch(Online.Problem safe) { fail(safe.getMessage()); }
                    catch(Exception invalid) { fail("无法完成登录，请重新打开书源"); }
                });
            } catch(Exception failed) {
                String reason=failed instanceof Online.Problem?failed.getMessage():"无法连接或解析书源，请稍后重试";
                main.post(()->{if(run==turn) fail(reason);});
            }
        });
    }

    private void submit(int index) {
        if(busy || closed) return;
        try {
            JSONObject data=new JSONObject();
            for(Map.Entry<String,Supplier<String>> entry:values.entrySet())
                data.put(entry.getKey(),entry.getValue().get());
            advance(new JSONObject().put("step",step).put("index",index).put("fields",data));
        } catch(JSONException invalid) { fail("无法读取表单内容"); }
    }

    private EditText input(String name,String content,boolean password) {
        EditText edit=new EditText(p);
        edit.setSingleLine(true);
        edit.setSaveEnabled(false);
        edit.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS |
                (password?InputType.TYPE_TEXT_VARIATION_PASSWORD:InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD));
        edit.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING|EditorInfo.IME_ACTION_NEXT);
        edit.setFilters(new InputFilter[]{new InputFilter.LengthFilter(1024)});
        edit.setTextSize(16);edit.setTextColor(INK);edit.setHintTextColor(SUB);
        edit.setBackground(p.fill(SOFT,14));
        edit.setPadding(p.dp(16),p.dp(12),p.dp(16),p.dp(12));
        edit.setMinimumHeight(p.dp(52));
        edit.setHint("请输入"+name);
        edit.setContentDescription(name);
        edit.setText(password?"":content);
        fields.addView(edit,FULL,AUTO);
        inputs.add(edit);
        return edit;
    }
    private void done(Runnable submit) {
        if(inputs.isEmpty()) return;
        EditText last=inputs.get(inputs.size()-1);
        last.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING|EditorInfo.IME_ACTION_DONE);
        last.setOnEditorActionListener((v,action,event)->{
            if(action!=EditorInfo.IME_ACTION_DONE) return false;
            submit.run();
            return true;
        });
    }
    private void verify() {
        clear();
        status.setText("书源需要验证，仅用于本次登录");
        fields.addView(p.label("验证码",17,INK,true));
        p.gap(fields,10);
        EditText code=input("验证码","",false);
        p.gap(fields,18);
        Runnable next=()->{
            if(code.length()==0) {code.setError("请输入验证码");return;}
            try { advance(new JSONObject().put("code",code.getText().toString())); }
            catch(JSONException invalid) { fail("无法提交验证码"); }
        };
        fields.addView(p.button("确认",true,next),FULL,AUTO);
        done(next);
        scroll.scrollTo(0,0);
    }
    private void display(JSONObject event) throws JSONException {
        clear();
        step=event.getInt("step");
        boolean retry=event.optBoolean("retry");
        status.setText("本机登录 · 仅向上方书源提交，请确认你信任该站点");
        if(retry) {
            fields.addView(p.label("书源未通过验证，请检查后重试",15,ERROR,true));
            p.gap(fields,18);
        }
        JSONArray rows=event.getJSONArray("items");
        // Preserve the rule's field groups. A later provider's fields must
        // never displace the login button belonging to the first password.
        int primary=-1,groupStart=0;
        for(int i=0;i<rows.length();i++) {
            JSONObject item=rows.getJSONObject(i);
            if(!"button".equals(item.getString("type"))) continue;
            if(primary<0) primary=i;
            if(item.optBoolean("accountLogin")) { primary=i;break; }
        }
        for(int i=0;i<rows.length();i++) {
            final int index=i;
            JSONObject item=rows.getJSONObject(i);
            String name=item.getString("name"),type=item.getString("type"),initial=item.optString("value","");
            boolean trigger=item.optBoolean("trigger");
            if("button".equals(type)) {
                List<Integer> actions=new ArrayList<>();
                do {
                    actions.add(i++);
                } while(i<rows.length() && "button".equals(rows.getJSONObject(i).getString("type")));
                buttons(rows,actions,primary,inputs.size()>groupStart);
                groupStart=inputs.size();
                i--;
                if(i+1<rows.length()) p.gap(fields,20);
                continue;
            }
            if("label".equals(type)) fields.addView(p.label(name,15,SUB,false));
            else if("toggle".equals(type)) {
                Switch toggle=new Switch(p);
                toggle.setText(name);toggle.setTextColor(INK);toggle.setTextSize(16);
                toggle.setSaveEnabled(false);
                toggle.setMinHeight(p.dp(48));
                toggle.setChecked("true".equalsIgnoreCase(initial) || "1".equals(initial));
                fields.addView(toggle,FULL,AUTO);
                values.put(name,()->String.valueOf(toggle.isChecked()));
                if(trigger) toggle.setOnCheckedChangeListener((v,on)->submit(index));
            } else {
                fields.addView(p.label(name,15,INK,true));
                p.gap(fields,8);
                if("select".equals(type) && item.getJSONArray("options").length()>0) {
                    JSONArray data=item.getJSONArray("options");
                    String[] options=new String[data.length()];
                    for(int n=0;n<options.length;n++) options[n]=data.getString(n);
                    int[] chosen={Math.max(0,Arrays.asList(options).indexOf(initial))};
                    values.put(name,()->options[chosen[0]]);
                    TextView select=p.button(options[chosen[0]]+"  ▾",false,()->{});
                    select.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
                    select.setOnClickListener(v->{
                        choices=new AlertDialog.Builder(p,dialogTheme).setTitle(name)
                                .setSingleChoiceItems(options,chosen[0],(d,which)->{
                                    d.dismiss();
                                    if(which==chosen[0]) return;
                                    chosen[0]=which;
                                    select.setText(options[which]+"  ▾");
                                    if(trigger) submit(index);
                                }).setNegativeButton("取消",null).show();
                    });
                    fields.addView(select,FULL,AUTO);
                } else {
                    EditText edit=input(name,initial,"password".equals(type));
                    values.put(name,()->edit.getText().toString());
                }
            }
            p.gap(fields,18);
        }
        scroll.scrollTo(0,0);
    }

    private void buttons(JSONArray rows,List<Integer> actions,int primary,boolean hasInput) throws JSONException {
        if(actions.remove(Integer.valueOf(primary))) {
            int confirm=primary;
            Runnable action=()->submit(confirm);
            fields.addView(p.button(rows.getJSONObject(confirm).getString("name"),true,action),FULL,AUTO);
            if(hasInput) done(action);
        }
        for(int offset=0;offset<actions.size();offset+=2) {
            LinearLayout line=p.row();
            p.gap(fields,10);
            for(int col=0;col<2 && offset+col<actions.size();col++) {
                int id=actions.get(offset+col);
                if(col>0) p.gap(line,10);
                p.add(line,p.button(rows.getJSONObject(id).getString("name"),false,()->submit(id)),0,AUTO,1);
            }
            fields.addView(line,FULL,AUTO);
        }
    }
}
