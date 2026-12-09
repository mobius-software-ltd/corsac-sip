package test.unit.gov.nist.javax.sip.stack.ioexception;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import test.tck.msgflow.callflows.AssertUntil;
import test.tck.msgflow.callflows.NetworkPortAssigner;

/**
 * Request the client transaction fails to send: IOExceptionEvent before TransactionTerminatedEvent.
 */
public class SendFailureEventOrderTest {

    private static final int TIMEOUT = 10000;
    /** T1 for the slow listener */
    private static final int SHORT_T1 = 100;
    /** time in processIOException, several T1 */
    private static final long SLOW_LISTENER = 1000;
    /** for a late IOExceptionEvent */
    private static final long LATE_EVENTS = 500;

    private int shootistPort;
    private int shootmePort;

    private Shootist shootist;
    private Shootme shootme;

    @Before
    public void setUp() throws Exception {
        shootistPort = NetworkPortAssigner.retrieveNextPort();
        shootmePort = NetworkPortAssigner.retrieveNextPort();
    }

    @After
    public void tearDown() throws Exception {
        if (shootist != null) {
            shootist.stop();
        }
        if (shootme != null) {
            shootme.stop();
        }
    }

    /** OIO UDP: INVITE fails on the first send. */
    @Test(timeout = 60000)
    public void testOioUdpSendFailure() throws Exception {
        shootist = new Shootist(shootistPort, shootmePort, MessageProcessorMode.OIO);

        shootist.sendFailingInvite();
        assertEventOrder(1);
    }

    /** NIO UDP: INVITE fails on the first send. */
    @Test(timeout = 60000)
    public void testNioUdpSendFailure() throws Exception {
        shootist = new Shootist(shootistPort, shootmePort, MessageProcessorMode.NIO);

        shootist.sendFailingInvite();
        assertEventOrder(1);
    }

    /** Netty UDP: INVITE over MAX_UDP_MESSAGE_SIZE. */
    @Test(timeout = 60000)
    public void testNettyUdpMessageTooLong() throws Exception {
        shootist = new Shootist(shootistPort, shootmePort, MessageProcessorMode.NETTY);

        shootist.sendFailingInvite();
        assertEventOrder(1);
    }

    /** OIO UDP, listener slower than T1: one IOExceptionEvent. */
    @Test(timeout = 60000)
    public void testOioUdpSendFailureSlowListener() throws Exception {
        shootist = new Shootist(shootistPort, shootmePort, MessageProcessorMode.OIO);
        shootist.retransmitTimer = SHORT_T1;
        shootist.ioExceptionDelay = SLOW_LISTENER;

        shootist.sendFailingInvite();
        assertEventOrder(1);
    }

    /** NIO UDP, listener slower than T1: one IOExceptionEvent. */
    @Test(timeout = 60000)
    public void testNioUdpSendFailureSlowListener() throws Exception {
        shootist = new Shootist(shootistPort, shootmePort, MessageProcessorMode.NIO);
        shootist.retransmitTimer = SHORT_T1;
        shootist.ioExceptionDelay = SLOW_LISTENER;

        shootist.sendFailingInvite();
        assertEventOrder(1);
    }

    /** Netty UDP, listener slower than T1: one IOExceptionEvent. */
    @Test(timeout = 60000)
    public void testNettyUdpMessageTooLongSlowListener() throws Exception {
        shootist = new Shootist(shootistPort, shootmePort, MessageProcessorMode.NETTY);
        shootist.retransmitTimer = SHORT_T1;
        shootist.ioExceptionDelay = SLOW_LISTENER;

        shootist.sendFailingInvite();
        assertEventOrder(1);
    }

    /** OIO UDP: in-dialog INFO fails on the first send. */
    @Test(timeout = 60000)
    public void testOioUdpInDialogSendFailure() throws Exception {
        shootme = new Shootme(shootmePort);
        shootist = new Shootist(shootistPort, shootmePort, MessageProcessorMode.OIO);

        establishDialog();
        shootist.sendFailingInfo();
        assertEventOrder(1);
    }

    /** NIO UDP: in-dialog INFO fails on the first send. */
    @Test(timeout = 60000)
    public void testNioUdpInDialogSendFailure() throws Exception {
        shootme = new Shootme(shootmePort);
        shootist = new Shootist(shootistPort, shootmePort, MessageProcessorMode.NIO);

        establishDialog();
        shootist.sendFailingInfo();
        assertEventOrder(1);
    }

    /** Netty UDP: in-dialog INFO over MAX_UDP_MESSAGE_SIZE, retransmitted once before it terminates. */
    @Test(timeout = 60000)
    public void testNettyUdpInDialogMessageTooLong() throws Exception {
        shootme = new Shootme(shootmePort);
        shootist = new Shootist(shootistPort, shootmePort, MessageProcessorMode.NETTY);

        establishDialog();
        shootist.sendFailingInfo();
        assertEventOrder(2);
    }

    private void establishDialog() throws Exception {
        shootist.sendInvite();
        assertTrue("INVITE must be answered 200", AssertUntil.assertUntil(shootist.getInviteOkAssertion(), TIMEOUT));
    }

    /** ioExceptions IOExceptionEvents, then TransactionTerminatedEvent; application data still set in each */
    private void assertEventOrder(int ioExceptions) throws Exception {
        assertTrue("failing transaction must terminate, events " + shootist.getEvents(),
                AssertUntil.assertUntil(shootist.getTerminatedAssertion(), TIMEOUT));
        Thread.sleep(LATE_EVENTS);
        assertTrue("listener must be done with every IOExceptionEvent",
                AssertUntil.assertUntil(shootist.getIoExceptionsHandledAssertion(), TIMEOUT));

        List<String> expected = new ArrayList<String>(Collections.nCopies(ioExceptions, Shootist.IO_EXCEPTION));
        expected.add(Shootist.TERMINATED);
        assertEquals("IOExceptionEvent must come before TransactionTerminatedEvent", expected, shootist.getEvents());
        assertEquals("application data must be there in processIOException",
                Collections.nCopies(ioExceptions, Boolean.TRUE), shootist.getIoExceptionAppData());
    }
}
