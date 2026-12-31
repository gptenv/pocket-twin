package org.gptenv.pockettwin;

import android.content.Context;
import android.text.Editable;
import android.text.InputType;
import android.text.Selection;
import android.view.KeyEvent;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.widget.TextView;

/** A real Android IME connection. Keep composing text local until committed. */
final class LiveKeyboard extends TextView {
    interface Target {
        void text(String text);
        void delete(int before,int after);
        void enter();
        void key(int symbol);
    }
    private final Target target;
    private Editable composition=Editable.Factory.getInstance().newEditable("");
    LiveKeyboard(Context context,Target target) {
        super(context);
        this.target=target;
        setFocusable(true);
        setFocusableInTouchMode(true);
        setSaveEnabled(false);
        setImportantForAutofill(IMPORTANT_FOR_AUTOFILL_NO);
        setSingleLine(true);
        reset();
    }
    void reset() {
        composition.clear();
        Selection.setSelection(composition,0);
        setText("Typing into guest");
    }
    @Override public boolean onCheckIsTextEditor() { return true; }
    @Override public InputConnection onCreateInputConnection(EditorInfo info) {
        info.inputType=InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD;
        info.imeOptions=EditorInfo.IME_ACTION_NONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_FULLSCREEN
                | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING;
        info.initialSelStart=info.initialSelEnd=0;
        return new BaseInputConnection(this,true) {
            @Override public Editable getEditable() { return composition; }
            @Override public boolean setComposingText(CharSequence text,int cursor) {
                composition.replace(0,composition.length(),text);
                Selection.setSelection(composition,composition.length());
                setText(composition.length()==0?"Typing into guest":composition.toString());
                return true;
            }
            @Override public boolean commitText(CharSequence text,int cursor) {
                reset();
                target.text(text.toString());
                return true;
            }
            @Override public boolean finishComposingText() {
                String value=composition.toString();
                reset();
                if (!value.isEmpty()) target.text(value);
                return true;
            }
            @Override public boolean deleteSurroundingText(int before,int after) {
                int n=Math.min(Math.max(0,before),composition.length());
                if (n>0) setComposingText(composition.subSequence(0,composition.length()-n).toString(),1);
                if (before>n || after>0) target.delete(Math.min(64,before-n),Math.min(64,after));
                return true;
            }
            @Override public boolean deleteSurroundingTextInCodePoints(int before,int after) {
                return deleteSurroundingText(before,after);
            }
            @Override public boolean sendKeyEvent(KeyEvent event) {
                int unicode=event.getUnicodeChar();
                int symbol=unicode>=32 && unicode<=126?unicode:ConsoleActivity.physicalSymbol(event);
                if(symbol==0) return super.sendKeyEvent(event);
                if(event.getAction()==KeyEvent.ACTION_DOWN) {
                    if(symbol==0xff08 && composition.length()>0) deleteSurroundingText(1,0);
                    else {
                        finishComposingText();
                        target.key(symbol);
                    }
                }
                return true;
            }
            @Override public boolean performEditorAction(int action) {
                finishComposingText();
                target.enter();
                return true;
            }
        };
    }
}
