package com.github.eka2l1.phone;

import android.content.Context;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.github.eka2l1.R;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

/** Device coverage for the nested game container, independent of a guest session. */
@RunWith(AndroidJUnit4.class)
public class GameViewportTest {
    private void ui(Runnable action){InstrumentationRegistry.getInstrumentation().runOnMainSync(action);}
    private void layout(View view){
        view.measure(View.MeasureSpec.makeMeasureSpec(1000,View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1600,View.MeasureSpec.EXACTLY));
        view.layout(0,0,1000,1600);
    }
    private static final class Fixture {
        final PhoneShellLayout shell;
        final FrameLayout target;
        final View game;
        final GameViewportStore store;
        Fixture(){
            Context context=InstrumentationRegistry.getInstrumentation().getTargetContext();
            String key="test:viewport:"+System.nanoTime();
            store=GameViewportStore.forKey(key);
            store.write(new ViewportGeometry.Rect(.2f,.2f,.8f,.8f));
            shell=new PhoneShellLayout(context);shell.setFrameEnabled(false);
            LinearLayout content=new LinearLayout(context);content.setOrientation(LinearLayout.VERTICAL);
            View toolbar=new View(context);toolbar.setId(R.id.toolbar);
            content.addView(toolbar,new LinearLayout.LayoutParams(-1,100));
            target=new FrameLayout(context);game=new View(context);
            target.addView(game,new FrameLayout.LayoutParams(-1,-1));
            content.addView(target,new LinearLayout.LayoutParams(-1,0,1));
            shell.addView(content);shell.setViewportTarget(target);shell.setGameLayoutKey(key);
        }
    }
    @Test public void customViewportRemeasuresNestedGameChildren(){ui(()->{
        Fixture f=new Fixture();
        try{
            layout(f.shell);
            assertEquals(200,f.target.getLeft());assertEquals(400,f.target.getTop());
            assertEquals(600,f.target.getWidth());assertEquals(900,f.target.getHeight());
            assertEquals(600,f.game.getWidth());assertEquals(900,f.game.getHeight());
        }finally{f.store.clear();}
    });}
    @Test public void resetRestoresFullAvailableAreaAndClearsOnlyThisGame(){ui(()->{
        Fixture f=new Fixture();
        try{
            layout(f.shell);f.shell.showViewportEditor();f.shell.resetViewportLayout();layout(f.shell);
            assertFalse(f.shell.isViewportEditing());assertFalse(f.shell.hasViewportLayout());assertNull(f.store.read());
            assertEquals(0,f.target.getLeft());assertEquals(100,f.target.getTop());
            assertEquals(1000,f.target.getWidth());assertEquals(1500,f.target.getHeight());
            assertEquals(1000,f.game.getWidth());assertEquals(1500,f.game.getHeight());
        }finally{f.store.clear();}
    });}
    @Test public void framedModeIgnoresCustomViewportAndRestoresItOnReturn(){ui(()->{
        Fixture f=new Fixture();
        try{
            layout(f.shell);f.shell.setFrameEnabled(true);layout(f.shell);
            assertEquals(0,f.target.getLeft());assertEquals(100,f.target.getTop());
            f.shell.setFrameEnabled(false);layout(f.shell);
            assertEquals(200,f.target.getLeft());assertEquals(400,f.target.getTop());
            assertEquals(600,f.game.getWidth());assertEquals(900,f.game.getHeight());
        }finally{f.store.clear();}
    });}
}
