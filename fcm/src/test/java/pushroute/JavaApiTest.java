package pushroute;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.Application;
import android.os.Looper;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * Every public call, as Java and the bridges of other frameworks see it: static, with no coroutine, no
 * Kotlin lambda and no default argument that Java cannot leave out. If one of them stops compiling here,
 * an app in Java or a wrapper breaks.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class JavaApiTest {
    private final Application app = RuntimeEnvironment.getApplication();

    @Before
    public void clean() {
        TestHooks.shutdown();
        Push.setLogLevel(LogLevel.NONE);
    }

    @After
    public void stop() {
        TestHooks.shutdown();
    }

    @Test
    public void everyCallIsStaticAndTakesNoKotlinType() {
        assertFalse(Push.isInitialized());
        assertNull(Push.getDeviceId());
        assertTrue(Push.isOptedIn());
        PushState state = Push.getState().getValue();
        assertFalse(state.isRegistered());
        assertFalse(state.isTokenRegistered());
        assertEquals(0, state.getPendingChanges());
        assertEquals(LoginStatus.LOGGED_OUT, state.getLogin());

        Push.addStateListener(s -> { });
        StateListener states = s -> { };
        Push.addStateListener(states);
        Push.removeStateListener(states);
        RefusalListener refusals = change -> change.getKind().name();
        Push.addRefusalListener(refusals);
        Push.removeRefusalListener(refusals);
        Push.setLoginProofProvider(userId -> null);
        Push.setLogListener((level, message) -> { });
        Push.setLogListener(null);
        Push.synced(ok -> { });
        Push.synced(1_000L, ok -> { });
        Push.deviceId(id -> { });

        Push.login("user-1", "proof");
        Push.logout();
        Push.trackOutcome("signup");
        Push.trackOutcome("purchase", 12.5);
        Push.trackOutcome("purchase", 12.5, "order-1");
        Push.track("cart_updated");
        Push.track("cart_updated", Collections.singletonMap("items", 2));
        Push.optOut();
        Push.optIn();
        Push.refresh();

        Push.User.addTag("plan", "pro");
        Push.User.addTag("level", 3);
        Push.User.addTag("paid", true);
        Push.User.addTag("likes", Arrays.asList("a", "b"));
        Map<String, Object> tags = new HashMap<>();
        tags.put("score", 4.5);
        Push.User.addTags(tags);
        Push.User.removeTag("plan");
        Push.User.removeTags(Arrays.asList("level"));
        Push.User.joinGroup("offers");
        Push.User.leaveGroup("offers");
        Push.User.setLanguage("es-MX");
        Push.User.setLanguage(null);
        assertNull(Push.User.getId());
        assertNull(Push.User.getLanguage());
        assertTrue(Push.User.getTags().isEmpty());
        assertTrue(Push.User.getGroups().isEmpty());
        TagValue typed = TagValue.of("text");
        assertEquals("text", typed.getRaw());

        ClickListener clicks = event -> event.getMessageId();
        Push.Notifications.addClickListener(clicks);
        Push.Notifications.removeClickListener(clicks);
        ForegroundListener foreground = event -> event.suppress();
        Push.Notifications.addForegroundListener(foreground);
        Push.Notifications.removeForegroundListener(foreground);
        SilentListener silent = message -> message.getData();
        Push.Notifications.addSilentListener(silent);
        Push.Notifications.removeSilentListener(silent);
        assertFalse(Push.Notifications.getPermission());
        Push.Notifications.countOpening("m1");
        Push.Notifications.countOpening("m1", "b1");

        PushChannel channel = new PushChannel("offers", "Offers");
        channel.setDescription("What is on sale");
        channel.setImportance(PushImportance.HIGH);
        channel.setGroup("shop");
        channel.setSound("none");
        channel.setVibrates(true);
        channel.setVibration(Arrays.asList(0L, 200L));
        channel.setLight("#112233");
        channel.setBadge(false);
        channel.setVisibility(PushVisibility.PUBLIC);
        channel.setBypassDnd(false);
        assertTrue(Push.Notifications.createChannelGroup(app, "shop", "Shop"));
        assertTrue(Push.Notifications.createChannelGroup(app, "shop", "Shop", "Of the shop"));
        assertTrue(Push.Notifications.createChannel(app, channel));
        Push.Notifications.deleteChannel(app, "offers");
        Push.Notifications.deleteChannelGroup(app, "shop");

        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        List<Boolean> answers = new ArrayList<>();
        Push.Notifications.requestPermission(activity, answers::add);
        Push.Notifications.openSettings(activity);

        Push.Activities.follow("Match");
        Push.Activities.unfollow("Match");
        Push.Activities.show("m1");
        Push.Activities.stop("m1");
        LiveActivityDrawer drawer = (context, live, builder) -> live.isEnded() ? null : builder.build();
        Push.Activities.setDrawer(drawer);
        Push.Activities.setDrawer(null);
        boolean promoted = Push.Activities.getArePromoted();

        Push.InApp.trigger("cart");
        Push.InApp.pause();
        Push.InApp.resume();
        Push.InApp.setDisplayListener(message -> message.getForm() != InAppMessage.Form.FULL);
        Push.InApp.setDisplayListener(null);
        InAppButtonListener buttons = event -> event.preventDefault();
        Push.InApp.addButtonListener(buttons);
        Push.InApp.removeButtonListener(buttons);
        Push.InApp.dismiss();
        Push.InApp.refresh();

        PushFcm.onNewToken();
        PushFcm.onNewToken("token");
        assertFalse(Push.initialize(app));
        Push.initialize(app, "my-app", "pk_test", "https://push.invalid", new PushOptions(false, false));
        assertTrue(Push.isInitialized());
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle();
    }
}
