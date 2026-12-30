// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1tv;

import android.content.Context;
import android.view.KeyEvent;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.Date;
import java.util.Locale;

final class InternetView extends LinearLayout {
    private final Internet log=Internet.INSTANCE;
    private final TextView totals, footer;
    private final TextView[] lines=new TextView[7];
    private final java.text.DateFormat clock=new java.text.SimpleDateFormat("h:mm:ss a",Locale.US);
    private int end;
    InternetView(Context c) {
        super(c);
        setOrientation(VERTICAL);
        setBackground(Ui.panel(c));
        int pad=Ui.dp(c,24);
        setPadding(pad,pad,pad,pad);
        addView(label("Internet activity   /   X1 TV",24,Ui.TEXT));
        totals=label("",17,Ui.GOOD);
        addView(totals,Ui.margins(c,0,6,0,12));
        for(int i=0;i<lines.length;i++) {
            lines[i]=label("",15,Ui.TEXT);
            lines[i].setSingleLine(false);
            lines[i].setMaxLines(2);
            lines[i].setEllipsize(android.text.TextUtils.TruncateAt.END);
            addView(lines[i],new LayoutParams(LayoutParams.MATCH_PARENT,Ui.dp(c,55)));
        }
        footer=label("",14,Ui.TEXT_2);
        addView(footer);
        addView(label("Response body bytes only. GTMedia traffic is outside X1 TV.",13,Ui.TEXT_3));
        setVisibility(GONE);
    }
    private TextView label(String s,int size,int color) {
        TextView view=Ui.text(getContext(),size,color,Ui.REGULAR);
        view.setText(s);
        return view;
    }
    private final Runnable tick=new Runnable() {
        public void run() {
            if(!isShown()) return;
            render();
            postDelayed(this,750);
        }
    };
    void open() {
        end=0;
        setVisibility(VISIBLE);
        removeCallbacks(tick);
        render();
        postDelayed(tick,750);
    }
    void close() { removeCallbacks(tick); setVisibility(GONE); }
    void key(int code) {
        int count=log.count();
        int step=code==KeyEvent.KEYCODE_DPAD_LEFT||code==KeyEvent.KEYCODE_DPAD_RIGHT?lines.length:1;
        if(code==KeyEvent.KEYCODE_DPAD_UP||code==KeyEvent.KEYCODE_DPAD_LEFT)
            end=end==0||end+step>=count?0:end+step;
        if(code==KeyEvent.KEYCODE_DPAD_DOWN||code==KeyEvent.KEYCODE_DPAD_RIGHT)
            end=Math.min(count,Math.max(Math.min(count,lines.length),(end==0?count:end)-step));
        render();
    }
    private void render() {
        totals.setText(log.summary());
        int n=end==0?log.count():end;
        for(int i=0;i<lines.length;i++) {
            if(i>=n) { lines[i].setText(i==0?"No requests this session":""); continue; }
            Internet.Entry e=log.at(n-1-i);
            lines[i].setTextColor(e.result.startsWith("Blocked")?Ui.FAIR:Ui.TEXT);
            String size=e.purpose.equals("GTMedia")?"":String.format(Locale.US,"    %,d B",e.bytes);
            lines[i].setText(clock.format(new Date(e.start))+"    "+e.purpose+"    "+e.result+size+"    "+e.peer+"\n"+e.address);
        }
        footer.setText((end==0?"Live":"History")+"    ·    ↑ ↓ Scroll    ·    ← → Page    ·    Back  Close");
    }
}
