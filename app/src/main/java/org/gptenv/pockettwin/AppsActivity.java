package org.gptenv.pockettwin;

import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

public final class AppsActivity extends Page {
    final List<Item> all = new ArrayList<>(), shown = new ArrayList<>();
    EditText filter;
    TextView count;

    final class Item {
        final String name;
        final ResolveInfo info;
        Item(ResolveInfo i) { info = i; name = i.loadLabel(getPackageManager()).toString(); }
    }

    final BaseAdapter adapter = new BaseAdapter() {
        @Override public int getCount() { return shown.size(); }
        @Override public Item getItem(int i) { return shown.get(i); }
        @Override public long getItemId(int i) { return i; }
        @Override public View getView(int i, View recycled, ViewGroup parent) {
            Item app = getItem(i);
            TextView row = recycled == null ? new TextView(AppsActivity.this) : (TextView) recycled;
            row.setTextColor(INK); row.setTextSize(17); row.setText(app.name);
            row.setMinHeight(dp(64)); row.setGravity(Gravity.CENTER_VERTICAL);
            Drawable icon = app.info.loadIcon(getPackageManager());
            if (icon != null) icon.setBounds(0,0,dp(36),dp(36));
            row.setCompoundDrawablesRelative(icon,null,null,null);
            row.setCompoundDrawablePadding(dp(16));
            return row;
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = box(false), c = box(false);
        mount(root);
        root.addView(c,new LinearLayout.LayoutParams(MATCH,MATCH));
        c.setPadding(dp(20),dp(10),dp(20),0);
        TextView up = text(c,"‹   Pocket Twin",16,accent,true);
        up.setMinHeight(dp(48)); up.setGravity(Gravity.CENTER_VERTICAL);
        up.setOnClickListener(v -> finish());
        text(c,work ? "Work apps" : "Personal apps",30,INK,true);
        filter = new EditText(this);
        filter.setSingleLine(); filter.setHint("Search this space"); filter.setTextColor(INK);
        filter.setHintTextColor(SUB);
        c.addView(filter,new LinearLayout.LayoutParams(MATCH,dp(54)));
        count = note(c,"");
        ListView list = new ListView(this);
        list.setAdapter(adapter);
        list.setOnItemClickListener((v,row,i,id) -> {
            android.content.pm.ActivityInfo app = shown.get(i).info.activityInfo;
            open(Intent.makeMainActivity(new ComponentName(app.packageName,app.name)));
        });
        c.addView(list,new LinearLayout.LayoutParams(MATCH,0,1));
        filter.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s,int a,int b,int d) {}
            public void onTextChanged(CharSequence s,int a,int b,int d) { refresh(); }
            public void afterTextChanged(Editable e) {}
        });
    }

    @Override protected void onResume() {
        super.onResume();
        all.clear();
        Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        for (ResolveInfo info : getPackageManager().queryIntentActivities(launcher,0)) {
            if (info.activityInfo.exported && !getPackageName().equals(info.activityInfo.packageName))
                all.add(new Item(info));
        }
        Collections.sort(all,(a,b) -> a.name.compareToIgnoreCase(b.name));
        refresh();
    }

    private void refresh() {
        String query = filter.getText().toString().toLowerCase(Locale.ROOT).trim();
        shown.clear();
        for (Item app : all) if (app.name.toLowerCase(Locale.ROOT).contains(query)
                || app.info.activityInfo.packageName.contains(query)) shown.add(app);
        count.setText(shown.size() + " launchable apps");
        adapter.notifyDataSetChanged();
    }
}
