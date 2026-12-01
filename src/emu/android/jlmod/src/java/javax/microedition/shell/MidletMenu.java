package javax.microedition.shell;

import android.view.Menu;
import android.view.MenuItem;

/** Optional entries can be absent from host-specific menu resources. */
final class MidletMenu {
    private MidletMenu() { }
    static void visible(Menu menu, int id, boolean visible) {
        MenuItem item = menu.findItem(id);
        if (item != null) item.setVisible(visible);
    }
    static void checked(Menu menu, int id, boolean checked) {
        MenuItem item = menu.findItem(id);
        if (item != null) item.setChecked(checked);
    }
    static void showAsAction(Menu menu, int id, int flags) {
        MenuItem item = menu.findItem(id);
        if (item != null) item.setShowAsAction(flags);
    }
}
