package nodomain.freeyourgadget.gadgetbridge.externalevents;

import android.app.Notification;
import android.graphics.drawable.Icon;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;

import androidx.core.app.NotificationCompat;
import androidx.core.app.Person;

import org.junit.Test;
import org.robolectric.Robolectric;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

import nodomain.freeyourgadget.gadgetbridge.model.NotificationSpec;
import nodomain.freeyourgadget.gadgetbridge.test.TestBase;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class NotificationListenerTest extends TestBase {

    @Test
    public void isOutsideNotificationTimes_samedayWindow_tooEarly_MustReturnTrue() {
        assertTrue(NotificationListener.isOutsideNotificationTimes(
            /* now= */ LocalTime.of(6, 0),
            /* start= */ LocalTime.of(7, 0),
            /* end= */ LocalTime.of(20, 0)
        ));
    }

    @Test
    public void isOutsideNotificationTimes_samedayWindow_withinWindow_MustReturnFalse() {
        assertFalse(NotificationListener.isOutsideNotificationTimes(
            /* now= */ LocalTime.of(10, 0),
            /* start= */ LocalTime.of(7, 0),
            /* end= */ LocalTime.of(20, 0)
        ));
    }

    @Test
    public void isOutsideNotificationTimes_samedayWindow_tooLate_MustReturnTrue() {
        assertTrue(NotificationListener.isOutsideNotificationTimes(
            /* now= */ LocalTime.of(21, 0),
            /* start= */ LocalTime.of(7, 0),
            /* end= */ LocalTime.of(20, 0)
        ));
    }

    @Test
    public void isOutsideNotificationTimes_crossMidnightWindow_tooEarly_MustReturnTrue() {
        assertTrue(NotificationListener.isOutsideNotificationTimes(
            /* now= */ LocalTime.of(18, 0),
            /* start= */ LocalTime.of(20, 0),
            /* end= */ LocalTime.of(7, 0)
        ));
    }

    @Test
    public void isOutsideNotificationTimes_crossMidnightWindow_withinWindow_MustReturnFalse() {
        assertFalse(NotificationListener.isOutsideNotificationTimes(
            /* now= */ LocalTime.of(21, 0),
            /* start= */ LocalTime.of(20, 0),
            /* end= */ LocalTime.of(7, 0)
        ));
        assertFalse(NotificationListener.isOutsideNotificationTimes(
            /* now= */ LocalTime.of(6, 0),
            /* start= */ LocalTime.of(20, 0),
            /* end= */ LocalTime.of(7, 0)
        ));
    }

    @Test
    public void isOutsideNotificationTimes_crossMidnightWindow_tooLate_MustReturnTrue() {
        assertTrue(NotificationListener.isOutsideNotificationTimes(
            /* now= */ LocalTime.of(8, 0),
            /* start= */ LocalTime.of(20, 0),
            /* end= */ LocalTime.of(7, 0)
        ));
    }

    @Test
    public void dissectNotificationTo_preservesStandardFieldsAndExtractsConversationMetadata() {
        final NotificationListener listener = new NotificationListener();
        final NotificationSpec spec = new NotificationSpec();

        final Person sender = new Person.Builder().setName("Alice").build();
        final Person user = new Person.Builder().setName("Me").build();
        final Notification notification = new NotificationCompat.Builder(getContext(), "test")
                .setContentTitle("Fallback title")
                .setContentText("Fallback body")
                .setStyle(new NotificationCompat.MessagingStyle(user)
                        .setConversationTitle("Family Group")
                        .addMessage("Latest message", System.currentTimeMillis(), sender))
                .build();
        final Bundle notificationExtras = NotificationCompat.getExtras(notification);
        final String standardTitle = notificationExtras.getCharSequence(Notification.EXTRA_TITLE).toString();
        final String standardBody = notificationExtras.getCharSequence(Notification.EXTRA_TEXT).toString();

        ReflectionHelpers.callInstanceMethod(
                listener,
                "dissectNotificationTo",
                ClassParameter.from(Notification.class, notification),
                ClassParameter.from(NotificationSpec.class, spec),
                ClassParameter.from(boolean.class, true)
        );

        assertEquals(standardTitle, spec.getTitle());
        assertEquals(standardBody, spec.getBody());
        assertEquals("Family Group", spec.getConversationTitle());
        assertEquals("Alice", spec.getConversationSender());
        assertEquals("Latest message", spec.getConversationBody());
    }

    @Test
    public void dissectNotificationTo_extractsConversationMetadataWithoutSenderOverride() {
        final NotificationListener listener = new NotificationListener();
        final NotificationSpec spec = new NotificationSpec();

        final Bundle extras = new Bundle();
        extras.putCharSequence(NotificationCompat.EXTRA_CONVERSATION_TITLE, "Chat Room");
        final Notification notification = new NotificationCompat.Builder(getContext(), "test")
                .setExtras(extras)
                .setStyle(new NotificationCompat.MessagingStyle(new Person.Builder().setName("Me").build())
                        .setConversationTitle("Chat Room")
                        .addMessage("Body text", System.currentTimeMillis(), new Person.Builder().setName("Bob").build()))
                .build();

        ReflectionHelpers.callInstanceMethod(
                listener,
                "dissectNotificationTo",
                ClassParameter.from(Notification.class, notification),
                ClassParameter.from(NotificationSpec.class, spec),
                ClassParameter.from(boolean.class, true)
        );

        assertEquals("Chat Room", spec.getConversationTitle());
        assertEquals("Bob", spec.getConversationSender());
        assertEquals("Body text", spec.getConversationBody());
        assertEquals(null, spec.getSender());
    }

    @Test
    public void populateNotificationIcon_preservesResourceOwner() {
        final Object previousVersion = ReflectionHelpers.getStaticField(Build.VERSION.class, "SDK_INT");
        try {
            ReflectionHelpers.setStaticField(Build.VERSION.class, "SDK_INT", 28);

            final Notification notification = new Notification.Builder(getContext())
                    .setSmallIcon(Icon.createWithResource("com.example.owner", android.R.drawable.ic_dialog_info))
                    .build();
            final NotificationSpec spec = new NotificationSpec();

            NotificationListener.populateNotificationIcon(notification, "com.example.source", spec);

            assertEquals(android.R.drawable.ic_dialog_info, spec.getIconId());
            assertEquals("com.example.owner", spec.getIconPackageId());
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION.class, "SDK_INT", previousVersion);
        }
    }

    @Test
    public void populateNotificationIcon_usesSourceForLegacyResource() {
        final Notification notification = new Notification();
        notification.icon = android.R.drawable.ic_dialog_alert;
        final NotificationSpec spec = new NotificationSpec();

        NotificationListener.populateNotificationIcon(notification, "com.example.source", spec);

        assertEquals(android.R.drawable.ic_dialog_alert, spec.getIconId());
        assertEquals("com.example.source", spec.getIconPackageId());
    }

    @Test
    public void handleMediaSessionNotification_nullPlaybackState_doesNotPostNullStateRunnable() {
        final NotificationListener listener = Robolectric.buildService(NotificationListener.class).create().get();
        final List<Runnable> posted = new ArrayList<>();
        final Handler recordingHandler = new Handler(Looper.getMainLooper()) {
            @Override
            public boolean sendMessageAtTime(final Message msg, final long uptimeMillis) {
                posted.add(msg.getCallback());
                return super.sendMessageAtTime(msg, uptimeMillis);
            }
        };
        ReflectionHelpers.setField(listener, "mHandler", recordingHandler);

        final MediaSession session = new MediaSession(getContext(), "test-null-state");
        try {
            session.setMetadata(new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, "Track 1")
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, "Artist A")
                    .build());
            session.setPlaybackState(null);

            assertTrue(listener.handleMediaSessionNotification(session.getSessionToken()));

            assertEquals(1, posted.size());
            assertNotNull(posted.get(0));
            assertNull(ReflectionHelpers.getField(listener, "mSetMusicStateRunnable"));
        } finally {
            recordingHandler.removeCallbacksAndMessages(null);
            session.release();
        }
    }

    @Test
    public void handleMediaSessionNotification_nullPlaybackStateAfterPreviousSession_doesNotRepostStaleState() {
        final NotificationListener listener = Robolectric.buildService(NotificationListener.class).create().get();
        final List<Runnable> posted = new ArrayList<>();
        final Handler recordingHandler = new Handler(Looper.getMainLooper()) {
            @Override
            public boolean sendMessageAtTime(final Message msg, final long uptimeMillis) {
                posted.add(msg.getCallback());
                return super.sendMessageAtTime(msg, uptimeMillis);
            }
        };
        ReflectionHelpers.setField(listener, "mHandler", recordingHandler);

        final MediaSession sessionWithState = new MediaSession(getContext(), "session-with-state");
        final MediaSession sessionWithoutState = new MediaSession(getContext(), "session-without-state");
        try {
            sessionWithState.setMetadata(new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, "Track 1")
                    .build());
            sessionWithState.setPlaybackState(new PlaybackState.Builder()
                    .setState(PlaybackState.STATE_PAUSED, 42000L, 0f)
                    .build());

            assertTrue(listener.handleMediaSessionNotification(sessionWithState.getSessionToken()));
            assertEquals(2, posted.size());
            final Runnable firstStateRunnable = ReflectionHelpers.getField(listener, "mSetMusicStateRunnable");
            assertNotNull(firstStateRunnable);

            sessionWithoutState.setMetadata(new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, "Track 2")
                    .build());
            sessionWithoutState.setPlaybackState(null);

            assertTrue(listener.handleMediaSessionNotification(sessionWithoutState.getSessionToken()));
            assertEquals(3, posted.size());
            assertNull(ReflectionHelpers.getField(listener, "mSetMusicStateRunnable"));
        } finally {
            recordingHandler.removeCallbacksAndMessages(null);
            sessionWithState.release();
            sessionWithoutState.release();
        }
    }
}
