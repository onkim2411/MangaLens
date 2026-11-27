package com.onyu.mangalens;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** 설정 화면 + 시작 버튼. */
public class MainActivity extends Activity {

    private static final int REQ_CAPTURE = 11;
    private static final int REQ_NOTI = 12;

    private RadioButton rGemini, rClaude;
    private EditText geminiKey, geminiModel, claudeKey, claudeModel, memo;
    private CheckBox sfx;
    private RadioButton rPanel, rOverlay;
    private LinearLayout geminiBox, claudeBox;
    private Button startBtn;

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private TextView label(LinearLayout parent, String s, boolean bold, float sp) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(12), 0, dp(4));
        parent.addView(t);
        return t;
    }

    private TextView hint(LinearLayout parent, String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        t.setTextColor(Color.GRAY);
        parent.addView(t);
        return t;
    }

    private EditText field(LinearLayout parent, String hintText, boolean password) {
        EditText e = new EditText(this);
        e.setHint(hintText);
        e.setSingleLine(true);
        if (password) e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        parent.addView(e);
        return e;
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setTitle("만화 번역 렌즈");

        ScrollView sv = new ScrollView(this);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(20), dp(12), dp(20), dp(40));
        sv.addView(col);

        hint(col, "시작하면 화면에 보이는 만화를 계속 지켜보다가, 스크롤을 멈출 때마다 말풍선 위에 한국어 번역을 덮어 보여줘요.");

        label(col, "번역 AI", true, 17);
        RadioGroup rg = new RadioGroup(this);
        rg.setOrientation(RadioGroup.HORIZONTAL);
        rGemini = new RadioButton(this); rGemini.setText("Google Gemini"); rGemini.setId(View.generateViewId());
        rClaude = new RadioButton(this); rClaude.setText("Claude"); rClaude.setId(View.generateViewId());
        rg.addView(rGemini); rg.addView(rClaude);
        col.addView(rg);

        geminiBox = new LinearLayout(this);
        geminiBox.setOrientation(LinearLayout.VERTICAL);
        label(geminiBox, "Gemini API 키", false, 15);
        geminiKey = field(geminiBox, "AIza…", true);
        hint(geminiBox, "aistudio.google.com 에서 'Get API key'로 발급");
        label(geminiBox, "모델 이름", false, 15);
        geminiModel = field(geminiBox, Prefs.DEF_GEMINI_MODEL, false);
        col.addView(geminiBox);

        claudeBox = new LinearLayout(this);
        claudeBox.setOrientation(LinearLayout.VERTICAL);
        label(claudeBox, "Claude API 키", false, 15);
        claudeKey = field(claudeBox, "sk-ant-…", true);
        hint(claudeBox, "console.anthropic.com 에서 발급");
        label(claudeBox, "모델 이름", false, 15);
        claudeModel = field(claudeBox, Prefs.DEF_CLAUDE_MODEL, false);
        col.addView(claudeBox);

        rg.setOnCheckedChangeListener((g, id) -> updateBoxes());

        label(col, "보여주는 방식", true, 17);
        RadioGroup mg = new RadioGroup(this);
        rPanel = new RadioButton(this); rPanel.setText("화면 아래에 줄글로 (말풍선엔 번호만)"); rPanel.setId(View.generateViewId());
        rOverlay = new RadioButton(this); rOverlay.setText("말풍선 위에 덮어씌우기"); rOverlay.setId(View.generateViewId());
        mg.addView(rPanel); mg.addView(rOverlay);
        col.addView(mg);

        label(col, "번역 방식", true, 17);
        sfx = new CheckBox(this);
        sfx.setText("효과음(의성어·의태어)도 번역");
        col.addView(sfx);
        label(col, "작품 메모 (선택)", false, 15);
        memo = new EditText(this);
        memo.setHint("예) 주인공 이름은 '하루키'. 선배에게는 존댓말, 친구끼리는 반말.");
        memo.setMinLines(3);
        memo.setGravity(Gravity.TOP | Gravity.START);
        memo.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        col.addView(memo);
        hint(col, "등장인물 이름 표기나 말투를 적어 두면 번역이 일관돼요.");

        startBtn = new Button(this);
        startBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(20);
        col.addView(startBtn, blp);
        startBtn.setOnClickListener(v -> {
            save();
            if (TranslateService.running) {
                startService(new Intent(this, TranslateService.class).setAction(TranslateService.ACTION_STOP));
                startBtn.postDelayed(this::refreshButton, 400);
            } else {
                begin();
            }
        });

        label(col, "사용법", true, 17);
        hint(col, "• 시작 후 브라우저로 가서 만화를 읽으면 돼요. 스크롤을 멈추고 2~5초 뒤 번역이 떠요.\n"
                + "• 화면에 뜨는 파란 동그라미: 짧게 누르면 일시정지/다시 시작, 길게 누르면 종료, 끌어서 옮기기.\n"
                + "• 동그라미 글자: 대기(멈추길 기다림) → …(번역 중) → N개(찾은 말풍선 수), !는 오류.\n"
                + "• 번역 칸은 살짝 비쳐 보여요. 그래야 번역 칸 위에서도 스크롤이 돼요(안드로이드 규칙).\n"
                + "• 한 번 번역한 화면은 기억해 둬서, 다시 돌아오면 바로 보여줘요.\n"
                + "• 화면이 멈춰 있으면 AI를 부르지 않아요. 화면이 바뀔 때만 요금이 들어요.");

        setContentView(sv);
        load();
    }

    @Override
    protected void onResume() {
        super.onResume();
        load(); // 앱이 자동으로 바꾼 모델 이름 등을 다시 불러옴
        refreshButton();
    }

    private void refreshButton() {
        startBtn.setText(TranslateService.running ? "번역 끄기" : "저장하고 번역 시작");
    }

    private void updateBoxes() {
        boolean claude = rClaude.isChecked();
        geminiBox.setVisibility(claude ? View.GONE : View.VISIBLE);
        claudeBox.setVisibility(claude ? View.VISIBLE : View.GONE);
    }

    private void load() {
        SharedPreferences p = Prefs.get(this);
        boolean claude = Prefs.isClaude(p);
        rGemini.setChecked(!claude);
        rClaude.setChecked(claude);
        geminiKey.setText(p.getString(Prefs.GEMINI_KEY, ""));
        geminiModel.setText(p.getString(Prefs.GEMINI_MODEL, Prefs.DEF_GEMINI_MODEL));
        claudeKey.setText(p.getString(Prefs.CLAUDE_KEY, ""));
        claudeModel.setText(p.getString(Prefs.CLAUDE_MODEL, Prefs.DEF_CLAUDE_MODEL));
        memo.setText(p.getString(Prefs.MEMO, ""));
        sfx.setChecked(p.getBoolean(Prefs.SFX, false));
        boolean overlayMode = "overlay".equals(p.getString(Prefs.MODE, "panel"));
        rPanel.setChecked(!overlayMode);
        rOverlay.setChecked(overlayMode);
        updateBoxes();
    }

    private void save() {
        Prefs.get(this).edit()
                .putString(Prefs.PROVIDER, rClaude.isChecked() ? "claude" : "gemini")
                .putString(Prefs.GEMINI_KEY, geminiKey.getText().toString().trim())
                .putString(Prefs.GEMINI_MODEL, geminiModel.getText().toString().trim())
                .putString(Prefs.CLAUDE_KEY, claudeKey.getText().toString().trim())
                .putString(Prefs.CLAUDE_MODEL, claudeModel.getText().toString().trim())
                .putString(Prefs.MEMO, memo.getText().toString())
                .putBoolean(Prefs.SFX, sfx.isChecked())
                .putString(Prefs.MODE, rOverlay.isChecked() ? "overlay" : "panel")
                .apply();
    }

    private void begin() {
        if (Prefs.key(Prefs.get(this)).isEmpty()) {
            Toast.makeText(this, "API 키를 먼저 입력해 주세요.", Toast.LENGTH_LONG).show();
            return;
        }
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "'다른 앱 위에 표시'를 허용한 뒤, 돌아와서 다시 눌러 주세요.", Toast.LENGTH_LONG).show();
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
            return;
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTI);
            return; // 결과를 받은 뒤 이어서 진행
        }
        askCapture();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_NOTI) askCapture(); // 거절해도 동작은 함
    }

    private void askCapture() {
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        Intent i;
        if (Build.VERSION.SDK_INT >= 34) {
            // '전체 화면' 공유로 바로 요청
            i = mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay());
        } else {
            i = mpm.createScreenCaptureIntent();
        }
        startActivityForResult(i, REQ_CAPTURE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_CAPTURE) return;
        if (resultCode != RESULT_OK || data == null) {
            Toast.makeText(this, "화면 공유를 허용해야 번역할 수 있어요.", Toast.LENGTH_LONG).show();
            return;
        }
        Intent svc = new Intent(this, TranslateService.class)
                .putExtra(TranslateService.EXTRA_CODE, resultCode)
                .putExtra(TranslateService.EXTRA_DATA, data);
        startForegroundService(svc);
        Toast.makeText(this, "번역을 시작했어요. 이제 만화를 열어 보세요!", Toast.LENGTH_LONG).show();
        moveTaskToBack(true);
    }
}
