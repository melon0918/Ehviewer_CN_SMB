/*
 * Copyright 2024 The Ehviewer Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.hippo.ehviewer.ui;

import android.content.Intent;
import android.content.res.TypedArray;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.view.MenuItem;
import android.view.View;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.content.res.AppCompatResources;
import androidx.appcompat.widget.SwitchCompat;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.drawable.DrawableCompat;

import com.hippo.ehviewer.R;
import com.hippo.ehviewer.Settings;
import com.hippo.ehviewer.client.SmbServerConfig;
import com.hippo.unifile.SmbFile;

import java.util.List;

public class SmbServerListActivity extends ToolbarActivity {

    private LinearLayout mServerContainer;
    private TextView mEmptyHint;
    private TextView mServersCount;
    private SwitchCompat mAutoSwitch;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_smb_server_list);
        setNavigationIcon(R.drawable.v_arrow_left_dark_x24);

        mAutoSwitch = findViewById(R.id.auto_switch);
        mServerContainer = findViewById(R.id.server_container);
        mEmptyHint = findViewById(R.id.empty_hint);
        mServersCount = findViewById(R.id.servers_count);
        Button addBtn = findViewById(R.id.add_server);

        mAutoSwitch.setChecked(Settings.getSmbAutoSwitch());
        mAutoSwitch.setOnCheckedChangeListener((buttonView, isChecked) ->
                Settings.setSmbAutoSwitch(isChecked));

        addBtn.setCompoundDrawablesWithIntrinsicBounds(
                tint(R.drawable.v_plus_dark_x24,
                        resolveThemeColor(android.R.attr.textColorSecondary)), null, null, null);
        addBtn.setOnClickListener(v -> {
            Intent intent = new Intent(this, SmbConfigActivity.class);
            startActivityForResult(intent, REQUEST_ADD_SERVER);
        });

        refreshServerList();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode == RESULT_OK) {
            refreshServerList();
        }
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == android.R.id.home) {
            finish();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    private static final int REQUEST_ADD_SERVER = 1;
    private static final int REQUEST_EDIT_SERVER = 2;

    private void refreshServerList() {
        mServerContainer.removeAllViews();
        List<SmbServerConfig> servers = Settings.getSmbServers();
        mServersCount.setText(getString(R.string.smb_servers_count, servers.size()));

        if (servers.isEmpty()) {
            mEmptyHint.setVisibility(View.VISIBLE);
            return;
        }
        mEmptyHint.setVisibility(View.GONE);

        int activeIndex = Settings.getSmbActiveIndex();
        int secondary = resolveThemeColor(android.R.attr.textColorSecondary);
        int primary = ContextCompat.getColor(this, R.color.colorPrimary);
        int red = ContextCompat.getColor(this, R.color.red_500);

        for (int i = 0; i < servers.size(); i++) {
            final int index = i;
            SmbServerConfig config = servers.get(i);
            boolean isActive = (i == activeIndex);

            View item = getLayoutInflater().inflate(R.layout.item_smb_server, mServerContainer, false);
            TextView avatar = item.findViewById(R.id.avatar);
            TextView title = item.findViewById(R.id.title);
            TextView subtitle = item.findViewById(R.id.subtitle);
            TextView activeBadge = item.findViewById(R.id.active_badge);
            ImageButton activateBtn = item.findViewById(R.id.btn_activate);
            ImageButton editBtn = item.findViewById(R.id.btn_edit);
            ImageButton deleteBtn = item.findViewById(R.id.btn_delete);
            View content = item.findViewById(R.id.content);

            String host = config.host;
            avatar.setText(host.isEmpty() ? "?" : host.substring(0, 1).toUpperCase());
            avatar.setBackgroundResource(isActive
                    ? R.drawable.bg_circle_smb : R.drawable.bg_circle_smb_inactive);

            title.setText(host + "/" + config.share);

            StringBuilder subtitleText = new StringBuilder();
            if (config.username != null && !config.username.isEmpty()) {
                subtitleText.append(config.username).append(" · ");
            }
            String path = config.path;
            subtitleText.append(path == null || path.isEmpty() ? "/" : path);
            subtitle.setText(subtitleText.toString());

            if (isActive) {
                activeBadge.setVisibility(View.VISIBLE);
                activeBadge.setText(R.string.smb_current);
            } else {
                activateBtn.setVisibility(View.VISIBLE);
                activateBtn.setImageDrawable(tint(R.drawable.v_check_dark_x24, primary));
                activateBtn.setOnClickListener(v -> {
                    Settings.setSmbActiveIndex(index);
                    SmbFile.disconnectShared();
                    refreshServerList();
                });
            }

            editBtn.setImageDrawable(tint(R.drawable.v_pencil_dark_x24, secondary));
            editBtn.setOnClickListener(v -> editServer(index));

            deleteBtn.setImageDrawable(tint(R.drawable.v_delete_red_x24, red));
            deleteBtn.setOnClickListener(v -> showDeleteConfirmDialog(index));

            content.setOnClickListener(v -> editServer(index));

            mServerContainer.addView(item);
        }
    }

    private void editServer(int index) {
        Intent intent = new Intent(this, SmbConfigActivity.class);
        intent.putExtra(SmbConfigActivity.EXTRA_SERVER_INDEX, index);
        startActivityForResult(intent, REQUEST_EDIT_SERVER);
    }

    private Drawable tint(int drawableRes, int color) {
        Drawable drawable = DrawableCompat.wrap(
                AppCompatResources.getDrawable(this, drawableRes)).mutate();
        DrawableCompat.setTint(drawable, color);
        return drawable;
    }

    private int resolveThemeColor(int attr) {
        TypedArray ta = getTheme().obtainStyledAttributes(new int[]{attr});
        int color = ta.getColor(0, Color.TRANSPARENT);
        ta.recycle();
        return color;
    }

    private void showDeleteConfirmDialog(int index) {
        List<SmbServerConfig> servers = Settings.getSmbServers();
        if (index < 0 || index >= servers.size()) return;

        String serverName = servers.get(index).host + "/" + servers.get(index).share;
        new AlertDialog.Builder(this)
                .setTitle(R.string.smb_delete_server)
                .setMessage(getString(R.string.smb_delete_server_confirm, serverName))
                .setPositiveButton(android.R.string.ok, (dialog, which) -> deleteServer(index))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void deleteServer(int deleteIndex) {
        List<SmbServerConfig> servers = Settings.getSmbServers();
        if (deleteIndex < 0 || deleteIndex >= servers.size()) return;

        servers.remove(deleteIndex);

        // Re-index passwords: shift entries down
        for (int i = deleteIndex; i < servers.size(); i++) {
            String pw = Settings.getSmbPassword(i + 1);
            Settings.setSmbPassword(i, pw);
        }
        Settings.setSmbPassword(servers.size(), "");

        Settings.setSmbServers(servers);

        // Adjust active index if needed
        int activeIndex = Settings.getSmbActiveIndex();
        if (servers.isEmpty()) {
            Settings.setSmbEnabled(false);
            SmbFile.disconnectShared();
        } else if (activeIndex >= servers.size()) {
            Settings.setSmbActiveIndex(0);
            SmbFile.disconnectShared();
        } else if (activeIndex == deleteIndex) {
            // Deleted the active server; move to index 0 (if available)
            if (!servers.isEmpty()) {
                Settings.setSmbActiveIndex(0);
                SmbFile.disconnectShared();
            }
        }

        refreshServerList();
    }
}
