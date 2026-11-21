package io.github.antigravitymobile;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public final class SessionStateMachineTest {
    @Test
    public void startsStoppedAndUninstalled() {
        SessionStateMachine.Snapshot snapshot = new SessionStateMachine().snapshot();

        assertEquals(SessionStateMachine.InstallState.NOT_INSTALLED, snapshot.installState());
        assertEquals(SessionStateMachine.RuntimeState.STOPPED, snapshot.runtimeState());
        assertEquals("尚未安装运行环境", snapshot.message());
    }

    @Test
    public void installationMustReachReadyBeforeStart() {
        SessionStateMachine machine = new SessionStateMachine();

        machine.beginInstall();
        machine.markInstallReady();

        assertEquals(SessionStateMachine.InstallState.READY, machine.snapshot().installState());
        assertEquals(SessionStateMachine.RuntimeState.STOPPED, machine.snapshot().runtimeState());
        machine.beginStart();
        assertEquals(SessionStateMachine.RuntimeState.STARTING, machine.snapshot().runtimeState());
    }

    @Test
    public void startBeforeInstallIsRejected() {
        SessionStateMachine machine = new SessionStateMachine();

        assertThrows(IllegalStateException.class, machine::beginStart);
        assertEquals(SessionStateMachine.RuntimeState.STOPPED, machine.snapshot().runtimeState());
    }

    @Test
    public void failedInstallDoesNotPretendToBeReady() {
        SessionStateMachine machine = new SessionStateMachine();

        machine.beginInstall();
        machine.markInstallFailed("归档校验失败");

        assertEquals(SessionStateMachine.InstallState.FAILED, machine.snapshot().installState());
        assertEquals(SessionStateMachine.RuntimeState.STOPPED, machine.snapshot().runtimeState());
        assertEquals("归档校验失败", machine.snapshot().message());
    }

    @Test
    public void runningSessionCanBeStoppedAndKeepsInstalledEnvironment() {
        SessionStateMachine machine = new SessionStateMachine();

        machine.beginInstall();
        machine.markInstallReady();
        machine.beginStart();
        machine.markRunning();
        machine.beginStop();
        machine.markStopped();

        assertEquals(SessionStateMachine.InstallState.READY, machine.snapshot().installState());
        assertEquals(SessionStateMachine.RuntimeState.STOPPED, machine.snapshot().runtimeState());
        assertEquals("运行环境已停止", machine.snapshot().message());
    }

    @Test
    public void crashIsDistinctFromExplicitStop() {
        SessionStateMachine machine = new SessionStateMachine();

        machine.beginInstall();
        machine.markInstallReady();
        machine.beginStart();
        machine.markRunning();
        machine.markCrashed("来宾进程异常退出");

        assertEquals(SessionStateMachine.RuntimeState.CRASHED, machine.snapshot().runtimeState());
        assertEquals("来宾进程异常退出", machine.snapshot().message());
    }
}
