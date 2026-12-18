// SPDX-License-Identifier: AGPL-3.0-only
package ridekit.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Arrays;
import java.util.function.Consumer;

import ridekit.LoginSession;

/** Host-owned sign-in form. Show and close on the main thread. */
public final class LoginDialog implements AutoCloseable {
    public interface Submit {
        /**
         * Return promptly. The temporary input array is erased when this call returns.
         * Report success or failure once, on any thread. Never log the input.
         */
        void submit(String account, char[] input, Consumer<Boolean> result);
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final LoginSession session;
    private final Submit submit;
    private final Runnable closed;
    private final AlertDialog box;
    private final EditText account, password;
    private final TextView feedback;
    private long pending;
    private boolean finished;

    private LoginDialog(Activity owner, LoginSession session, Submit submit, Runnable closed) {
        this.session = session;
        this.submit = submit;
        this.closed = closed;
        LinearLayout form = new LinearLayout(owner);
        form.setOrientation(LinearLayout.VERTICAL);
        float density = owner.getResources().getDisplayMetrics().density;
        int inset = Math.round(22 * density);
        form.setPadding(inset, Math.round(8 * density), inset, 0);
        form.setSaveEnabled(false);
        form.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        account = field(owner, "手机号或邮箱", InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
                EditorInfo.IME_ACTION_NEXT);
        password = field(owner, "密码", InputType.TYPE_TEXT_VARIATION_PASSWORD,
                EditorInfo.IME_ACTION_DONE);
        form.addView(account);
        form.addView(password);
        feedback = new TextView(owner);
        feedback.setVisibility(View.GONE);
        feedback.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        form.addView(feedback);
        ScrollView scroll = new ScrollView(owner);
        scroll.addView(form);
        CharSequence app = owner.getApplicationInfo().loadLabel(owner.getPackageManager());
        box = new AlertDialog.Builder(owner).setTitle("登录 " + app)
                .setView(scroll).setPositiveButton("登录", null).setNegativeButton("取消", null).create();
        box.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        box.setOnCancelListener(d -> finish());
        box.setOnDismissListener(d -> finish());
    }

    private static EditText field(Activity owner, String hint, int variation, int action) {
        EditText text = new EditText(owner);
        text.setSingleLine(true);
        text.setInputType(InputType.TYPE_CLASS_TEXT | variation);
        text.setHint(hint);
        text.setImeOptions(action | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        text.setSaveEnabled(false);
        text.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        return text;
    }

    public static LoginDialog show(Activity owner, LoginSession session, Submit submit, Runnable closed) {
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("Main thread required");
        if (session.state() != LoginSession.State.SIGNED_OUT) throw new IllegalStateException("Sign-in already active");
        LoginDialog dialog = new LoginDialog(owner, session, submit, closed);
        dialog.show();
        return dialog;
    }

    private void show() {
        box.show();
        box.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v -> close());
        box.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> send());
        password.setOnEditorActionListener((v, action, event) -> {
            if (action != EditorInfo.IME_ACTION_DONE) return false;
            send();
            return true;
        });
    }

    private void send() {
        if (finished || pending != 0) return;
        String who = account.getText().toString().trim();
        if (who.isEmpty() || password.length() == 0) {
            (who.isEmpty() ? account : password).requestFocus();
            failed(who.isEmpty() ? "请输入手机号或邮箱" : "请输入密码");
            return;
        }
        if (session.state() != LoginSession.State.SIGNED_OUT) {
            close();
            return;
        }
        long attempt = session.begin();
        pending = attempt;
        feedback.setVisibility(View.GONE);
        setSending(true);
        char[] input = new char[password.length()];
        password.getText().getChars(0, input.length, input, 0);
        password.getText().clear();
        try {
            submit.submit(who, input, ok -> main.post(() -> result(attempt, Boolean.TRUE.equals(ok))));
        } catch (RuntimeException failure) {
            result(attempt, false);
            throw failure;
        } finally {
            Arrays.fill(input, '\0');
        }
    }

    private void result(long attempt, boolean accepted) {
        if (finished || pending != attempt) return;
        if (!box.isShowing()) {
            finish();
            return;
        }
        pending = 0;
        if (!session.finish(attempt, accepted) || accepted) close();
        else failed("登录未成功，请重试");
    }

    private void setSending(boolean sending) {
        account.setEnabled(!sending);
        password.setEnabled(!sending);
        Button button = box.getButton(AlertDialog.BUTTON_POSITIVE);
        button.setEnabled(!sending);
        button.setText(sending ? "正在登录…" : "登录");
    }

    private void failed(String message) {
        setSending(false);
        feedback.setText(message);
        feedback.setVisibility(View.VISIBLE);
    }

    @Override public void close() {
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("Main thread required");
        if (finished) return;
        box.dismiss();
        finish();
    }

    private void finish() {
        if (finished) return;
        finished = true;
        if (pending != 0) session.finish(pending, false);
        pending = 0;
        password.getText().clear();
        account.getText().clear();
        closed.run();
    }
}
