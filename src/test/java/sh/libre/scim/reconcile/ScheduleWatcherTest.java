package sh.libre.scim.reconcile;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.component.ComponentModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;
import org.keycloak.models.RealmModel;
import org.keycloak.models.RealmProvider;
import org.keycloak.timer.TimerProvider;

import sh.libre.scim.config.ScimSettings;
import sh.libre.scim.storage.ScimStorageProviderFactory;

class ScheduleWatcherTest {

    private final KeycloakSessionFactory factory = mock(KeycloakSessionFactory.class);
    private final KeycloakSession session = mock(KeycloakSession.class);
    private final TimerProvider timer = mock(TimerProvider.class);
    private final RealmModel realm = mock(RealmModel.class);
    private final List<ComponentModel> components = new ArrayList<>();

    @BeforeEach
    void setUp() {
        ScheduleWatcher.clearForTests();
        var realms = mock(RealmProvider.class);
        when(session.realms()).thenReturn(realms);
        when(session.getProvider(TimerProvider.class)).thenReturn(timer);
        when(realms.getRealmsStream()).thenAnswer(i -> Stream.of(realm));
        when(realm.getId()).thenReturn("realm-1");
        when(realm.getComponentsStream()).thenAnswer(i -> components.stream());
    }

    @AfterEach
    void tearDown() {
        ScheduleWatcher.clearForTests();
    }

    private static ComponentModel component(String driftSeconds) {
        var c = new ComponentModel();
        c.setId("comp-1");
        c.setProviderId(ScimStorageProviderFactory.ID);
        c.put(ScimSettings.DRIFT_CHECK_INTERVAL_SECONDS, driftSeconds);
        return c;
    }

    private static String driftTask() {
        return DriftScheduler.taskName("comp-1");
    }

    @Test
    void aComponentSavedOnAnotherNodeIsScheduledOnceAndThenLeftAlone() {
        components.add(component("300"));

        ScheduleWatcher.check(factory, session);
        ScheduleWatcher.check(factory, session);

        verify(timer, times(1)).scheduleTask(any(org.keycloak.timer.ScheduledTask.class), eq(300_000L), eq(driftTask()));
    }

    @Test
    void aChangedIntervalIsScheduledAgain() {
        ScheduleWatcher.apply(factory, session, "realm-1", component("300"));
        components.add(component("600"));

        ScheduleWatcher.check(factory, session);

        verify(timer).scheduleTask(any(org.keycloak.timer.ScheduledTask.class), eq(600_000L), eq(driftTask()));
    }

    @Test
    void anUnchangedComponentIsNotScheduledAgain() {
        ScheduleWatcher.apply(factory, session, "realm-1", component("300"));
        components.add(component("300"));

        ScheduleWatcher.check(factory, session);

        verify(timer, times(1)).scheduleTask(any(org.keycloak.timer.ScheduledTask.class), anyLong(), eq(driftTask()));
    }

    @Test
    void aComponentRemovedOnAnotherNodeIsCancelled() {
        ScheduleWatcher.apply(factory, session, "realm-1", component("300"));

        ScheduleWatcher.check(factory, session);

        verify(timer).cancelTask(driftTask());
        ScheduleWatcher.check(factory, session);
        verify(timer, times(1)).cancelTask(driftTask());
    }
}
