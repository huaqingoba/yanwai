package dev.jev.wechatmood.hook;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.util.TypedValue;
import android.view.ContextThemeWrapper;
import android.view.Display;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;

import java.util.ArrayList;

/** Platform-only instrumentation. All windows are measured and drawn off screen. */
public class AppDialogRenderTest extends Instrumentation {
    private interface RenderCheck {
        void run(AppDialog style);
    }

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        start();
    }

    @Override public void onStart() {
        boolean passed = runCase(1, "roundedBackgroundHasThemedStrokeAndFill", AppDialogRenderTest::roundedBackgroundHasThemedStrokeAndFill);
        passed &= runCase(2, "buttonsUseAccentDangerAndDisabledColors", AppDialogRenderTest::buttonsUseAccentDangerAndDisabledColors);
        passed &= runCase(3, "rangeControlsUseThemedTextAndSelection", AppDialogRenderTest::rangeControlsUseThemedTextAndSelection);
        passed &= runCase(4, "reopenedDialogRendersInLightAndDark", AppDialogRenderTest::reopenedDialogRendersInLightAndDark);
        Bundle result = new Bundle();
        result.putString("stream", passed ? "AppDialog render checks passed\n" : "AppDialog render checks failed\n");
        finish(passed ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
    }

    private boolean runCase(int index, String name, RenderCheck test) {
        Bundle status = new Bundle();
        status.putString("class", getClass().getName());
        status.putString("test", name);
        status.putInt("numtests", 4);
        status.putInt("current", index);
        sendStatus(1, status);
        runOnMainSync(() -> {
            try {
                for (int mode : new int[]{Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES}) {
                    int fill = mode == Configuration.UI_MODE_NIGHT_YES ? Color.rgb(38, 40, 44) : Color.WHITE;
                    AppDialog style = style(getTargetContext(), mode);
                    check(style.getTheme().getDialogSurface() == fill, "surface for current uiMode");
                    test.run(style);
                }
            } catch (Throwable failure) {
                status.putString("stack", Log.getStackTraceString(failure));
            }
        });
        boolean passed = !status.containsKey("stack");
        sendStatus(passed ? 0 : -2, status);
        return passed;
    }

    private static AppDialog style(Context context, int mode) {
        Display display = context.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        Context visual = context.createDisplayContext(display);
        if (Build.VERSION.SDK_INT >= 30) {
            visual = visual.createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION, null);
        }
        ContextThemeWrapper host = new ContextThemeWrapper(visual, android.R.style.Theme_Material);
        Configuration configuration = new Configuration();
        configuration.uiMode = mode;
        host.applyOverrideConfiguration(configuration);
        return new AppDialog(host);
    }

    private static void roundedBackgroundHasThemedStrokeAndFill(AppDialog style) {
        AlertDialog dialog = style.builder(false).setTitle("标题").setMessage("正文").create();
        GradientDrawable drawable = (GradientDrawable) dialog.getWindow().getDecorView().getBackground();
        ReplyTheme theme = style.getTheme();
        int fill = theme.getDialogSurface();
        check(drawable.getCornerRadius() == theme.dp(16), "16dp corner radius");
        int side = theme.dp(64);
        Bitmap bitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888);
        drawable.setBounds(0, 0, side, side);
        drawable.draw(new Canvas(bitmap));
        check(bitmap.getPixel(0, 0) == Color.TRANSPARENT, "transparent outer corner");
        check(bitmap.getPixel(side / 2, 0) == theme.getBorder(), "border color");
        check(bitmap.getPixel(side / 2, Math.max(1, theme.dp(1))) == fill, "1dp stroke");
        check(bitmap.getPixel(side / 2, side / 2) == fill, "surface color");
    }

    private static void buttonsUseAccentDangerAndDisabledColors(AppDialog style) {
        ReplyTheme theme = style.getTheme();
        for (boolean destructive : new boolean[]{false, true}) {
            AlertDialog dialog = style.builder(destructive).setTitle("标题").setMessage("正文")
                    .setPositiveButton("确定", null).setNeutralButton("复制", null).setNegativeButton("取消", null).create();
            for (int id : new int[]{AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEUTRAL, AlertDialog.BUTTON_NEGATIVE}) {
                Button button = dialog.getButton(id);
                int expected = destructive && id == AlertDialog.BUTTON_POSITIVE ? theme.getError() : theme.getAccent();
                check(button.getCurrentTextColor() == expected, "action color");
                check(Math.min(button.getMinWidth(), button.getMinHeight()) >= theme.dp(44), "44dp target");
                button.setEnabled(false);
                check(button.getCurrentTextColor() == theme.getMuted(), "disabled color");
            }
        }
    }

    private static void rangeControlsUseThemedTextAndSelection(AppDialog style) {
        AlertDialog.Builder builder = style.builder(false);
        Context context = builder.getContext();
        ReplyTheme theme = style.getTheme();
        LinearLayout form = new LinearLayout(context);
        form.setOrientation(LinearLayout.VERTICAL);
        RadioGroup options = new RadioGroup(context);
        style.spaceItems(options);
        RadioButton choice = style.radio(new RadioButton(context));
        options.addView(choice);
        choice.setChecked(true);
        EditText input = style.input(new EditText(context));
        TextView status = new TextView(context);
        style.bodyText(status, true);
        form.addView(options);
        form.addView(input);
        form.addView(status);
        AlertDialog dialog = builder.setTitle("范围").setView(form).setPositiveButton("确定", null).create();
        ArrayList<View> headings = new ArrayList<>();
        dialog.getWindow().getDecorView().findViewsWithText(headings, "范围", View.FIND_VIEWS_WITH_TEXT);
        TextView title = (TextView) headings.get(0);
        check(title.isAccessibilityHeading() && title.getTypeface().isBold(), "bold heading");
        check(title.getTextSize() == sp(context, 16) && title.getCurrentTextColor() == theme.getInk(), "16sp title");
        View content = (View) form.getParent();
        check(content.getPaddingLeft() == theme.dp(20) && content.getPaddingRight() == theme.dp(20), "content side padding");
        check(content.getPaddingTop() == theme.dp(16) && content.getPaddingBottom() == theme.dp(16), "content vertical padding");
        check(options.getDividerDrawable().getIntrinsicHeight() == theme.dp(12), "radio spacing");
        check(choice.getButtonTintList().getColorForState(choice.getDrawableState(), 0) == theme.getAccent(), "checked radio");
        check(choice.getCurrentTextColor() == theme.getInk() && input.getCurrentTextColor() == theme.getInk(), "form text");
        check(input.getCurrentHintTextColor() == theme.getMuted() && status.getCurrentTextColor() == theme.getMuted(), "secondary text");
        check(input.getTextSize() == sp(context, 14) && status.getTextSize() == sp(context, 12), "body and secondary text sizes");
    }

    private static float sp(Context context, int size) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, size, context.getResources().getDisplayMetrics());
    }

    private static void reopenedDialogRendersInLightAndDark(AppDialog style) {
        ReplyTheme theme = style.getTheme();
        StringBuilder label = new StringBuilder("读取中");
        AlertDialog dialog = style.builder(false).setTitle("选择范围")
                .setItems(new CharSequence[]{label}, (d, which) -> {}).setNegativeButton("取消", null).create();
        ListView list = dialog.getListView();
        label.replace(0, label.length(), "最近 20 条");
        list.invalidateViews();
        TextView item = (TextView) list.getAdapter().getView(0, null, list);
        check(item.getText().toString().contentEquals(label), "live menu label");
        check(list.getDividerHeight() == theme.dp(12), "12dp list spacing");
        View view = dialog.getWindow().getDecorView();
        view.measure(View.MeasureSpec.makeMeasureSpec(theme.dp(320), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(theme.dp(600), View.MeasureSpec.AT_MOST));
        view.layout(0, 0, view.getMeasuredWidth(), view.getMeasuredHeight());
        Bitmap image = Bitmap.createBitmap(view.getWidth(), view.getHeight(), Bitmap.Config.ARGB_8888);
        view.draw(new Canvas(image));
        check(image.getPixel(0, 0) == Color.TRANSPARENT, "rounded window corner");
        int[] pixels = new int[image.getWidth() * image.getHeight()];
        image.getPixels(pixels, 0, image.getWidth(), 0, 0, image.getWidth(), image.getHeight());
        boolean surface = false, text = false, action = false;
        for (int pixel : pixels) {
            surface |= pixel == theme.getDialogSurface();
            text |= pixel == theme.getInk();
            action |= pixel == theme.getAccent();
        }
        check(surface && text && action, "rendered dialog surface, text and action");
    }

    private static void check(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
    }
}
