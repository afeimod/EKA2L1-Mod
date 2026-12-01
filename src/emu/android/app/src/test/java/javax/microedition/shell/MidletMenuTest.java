package javax.microedition.shell;

import android.view.Menu;
import android.view.MenuItem;
import java.io.File;
import java.lang.reflect.Proxy;
import java.util.HashSet;
import java.util.Set;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.Test;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import static org.junit.Assert.*;

public class MidletMenuTest {
    @Test public void missingOptionalItemsDoNotCrash() {
        Menu menu = (Menu) Proxy.newProxyInstance(Menu.class.getClassLoader(), new Class<?>[]{Menu.class},
                (proxy, method, args) -> null);
        MidletMenu.visible(menu, 123, false);
        MidletMenu.checked(menu, 123, true);
        MidletMenu.showAsAction(menu, 123, MenuItem.SHOW_AS_ACTION_ALWAYS);
    }

    @Test public void existingItemsReceiveVisibilityAndCheckState() {
        boolean[] visible = {true};
        boolean[] checked = {false};
        int[] action = {-1};
        MenuItem item = (MenuItem) Proxy.newProxyInstance(MenuItem.class.getClassLoader(), new Class<?>[]{MenuItem.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("setVisible")) visible[0] = (Boolean) args[0];
                    if (method.getName().equals("setChecked")) checked[0] = (Boolean) args[0];
                    if (method.getName().equals("setShowAsAction")) action[0] = (Integer) args[0];
                    return method.getReturnType() == MenuItem.class ? proxy : null;
                });
        Menu menu = (Menu) Proxy.newProxyInstance(Menu.class.getClassLoader(), new Class<?>[]{Menu.class},
                (proxy, method, args) -> method.getName().equals("findItem") ? item : null);
        MidletMenu.visible(menu, 123, false);
        MidletMenu.checked(menu, 123, true);
        MidletMenu.showAsAction(menu, 123, MenuItem.SHOW_AS_ACTION_ALWAYS);
        assertFalse(visible[0]);
        assertTrue(checked[0]);
        assertEquals(MenuItem.SHOW_AS_ACTION_ALWAYS, action[0]);
    }

    @Test public void realMenuContainsLogAndBothTextureTogglesOutsideCanvasGroup() throws Exception {
        File xml = new File("../jlmod/src/res/menu/jlmod_midlet_displayable.xml");
        NodeList items = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml)
                .getElementsByTagName("item");
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < items.getLength(); i++) {
            Element item = (Element) items.item(i);
            String id = item.getAttribute("android:id").replace("@+id/", "");
            ids.add(id);
            if (id.equals("action_texture_dump") || id.equals("action_texture_replace")) {
                assertEquals("true", item.getAttribute("android:checkable"));
                for (Node parent = item.getParentNode(); parent instanceof Element; parent = parent.getParentNode())
                    assertNotEquals("@+id/action_group_canvas", ((Element) parent).getAttribute("android:id"));
            }
        }
        for (String id : new String[]{"action_save_log", "action_lock_orientation", "action_ime_keyboard",
                "action_take_screenshot", "action_submenu_vk", "action_layout_edit_finish",
                "action_texture_options", "action_texture_dump", "action_texture_replace"})
            assertTrue("Missing runtime menu item: " + id, ids.contains(id));
    }
}
