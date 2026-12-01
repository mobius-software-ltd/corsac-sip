package test.unit.gov.nist.javax.sip.stack.proxy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Properties;

import javax.sip.ListeningPoint;
import javax.sip.header.ProxyAuthenticateHeader;
import javax.sip.message.Request;
import javax.sip.message.Response;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import gov.nist.javax.sip.DialogTimeoutEvent;
import test.tck.msgflow.callflows.AssertUntil;
import test.tck.msgflow.callflows.NetworkPortAssigner;
import test.tck.msgflow.callflows.TestAssertion;
import test.unit.gov.nist.javax.sip.stack.proxy.Records.MessageRecord;

/**
 * Proxy call flows: shootist (UAC) - proxy - shootme(s) (UAS),
 */
public class ProxyTest {

    private static final int TIMEOUT = 10000;
    /** proxy timeout of a branch, ms */
    private static final long PROXY_TIMEOUT = 30000;
    /** past the 30 s proxy timeout */
    private static final int PROXY_TIMEOUT_WAIT = 45000;
    /** EARLY_DIALOG_TIMEOUT_SECONDS on the UAC, for the early dialogs of forks that never answer it */
    private static final int EARLY_DIALOG_TIMEOUT = 30;
    /** dialogs linger 8 s, UDP non-INVITE server transactions wait Timer J (32 s) */
    private static final int CLEANUP = 40000;
    /** the early dialog of the losing fork has to time out on the UAC first */
    private static final int EARLY_CLEANUP = 60000;
    /** once everything is clean, nothing may come or go for that long */
    private static final long LINGER = 8000;
    /** the proxy challenges for its own host */
    private static final String PROXY_REALM = "127.0.0.1";

    private int shootistPort;
    private int proxyPort;
    private int shootmePort;
    private int shootme2Port;

    private Shootist shootist;
    private Proxy proxy;
    private Shootme shootme;
    private Shootme shootme2;

    @Before
    public void setUp() throws Exception {
        shootistPort = NetworkPortAssigner.retrieveNextPort();
        proxyPort = NetworkPortAssigner.retrieveNextPort();
        shootmePort = NetworkPortAssigner.retrieveNextPort();
        shootme2Port = NetworkPortAssigner.retrieveNextPort();
    }

    @After
    public void tearDown() throws Exception {
        if (shootist != null) {
            shootist.stop();
        }
        if (proxy != null) {
            proxy.stop();
        }
        if (shootme != null) {
            shootme.stop();
        }
        if (shootme2 != null) {
            shootme2.stop();
        }
    }

    /** Flow 1: regular call, BYE from the UAS; UDP towards the UAC, TCP towards the UAS. */
    @Test(timeout = 90000)
    public void testRegularFlowWithByeFromUAS() throws Exception {
        proxy = new Proxy(proxyPort, ListeningPoint.TCP, null);
        regularFlowWithByeFromUAS(ListeningPoint.UDP, ListeningPoint.TCP);
        assertTrue("stateful", proxy.getTransactionsCreated() > 0);
        assertEquals("the proxy sends its own 100 before it forwards the INVITE, the 100 of the UAS stays there",
                Arrays.asList("100/INVITE", "INVITE"), Records.names(proxy.getSent()).subList(0, 2));
    }

    /** Flow 2: UPDATE from the UAC in the early dialog, then 200 INVITE, BYE from the UAC; UDP on both legs. */
    @Test(timeout = 90000)
    public void testUpdateInEarlyDialogWithByeFromUAC() throws Exception {
        proxy = new Proxy(proxyPort, ListeningPoint.UDP, null);
        shootme = new Shootme(shootmePort, ListeningPoint.UDP);
        // 2xx well after the early UPDATE so they cannot race
        shootme.okDelay = 1500;
        shootist = new Shootist(shootistPort, proxyPort, ListeningPoint.UDP, null);
        shootist.sendUpdate = true;
        shootist.byeDelay = 1000;

        shootist.sendInvite(shootmePort, ListeningPoint.UDP);
        assertTrue("INVITE must be answered 200", AssertUntil.assertUntil(shootist.getInviteOkAssertion(), TIMEOUT));
        assertTrue("UAC must get 200 to its BYE", AssertUntil.assertUntil(shootist.getByeOkAssertion(), TIMEOUT));
        assertTrue("BYE must reach the UAS", AssertUntil.assertUntil(shootme.getByeAssertion(), TIMEOUT));
        assertNothingLeft();

        assertMessages("UAC responses", shootist.getReceivedResponses(), "100/INVITE", "183/INVITE", "200/UPDATE",
                "200/INVITE", "200/BYE");
        assertMessages("UAC requests", shootist.getReceivedRequests());
        assertMessages("UAC sent", shootist.getSentRequests(), "INVITE", "UPDATE", "ACK", "BYE");
        assertMessages("proxy requests", proxy.getReceivedRequests(), "INVITE", "UPDATE", "ACK", "BYE");
        assertMessages("proxy responses", proxy.getReceivedResponses(), "100/INVITE", "183/INVITE", "200/UPDATE",
                "200/INVITE", "200/BYE");
        assertMessages("proxy sent requests", proxy.getSentRequests(), "INVITE", "UPDATE", "ACK", "BYE");
        assertMessages("proxy sent responses", proxy.getSentResponses(), "100/INVITE", "183/INVITE", "200/UPDATE",
                "200/INVITE", "200/BYE");
        assertMessages("UAS requests", shootme.getReceivedRequests(), "INVITE", "UPDATE", "ACK", "BYE");
        assertMessages("UAS responses", shootme.getReceivedResponses());

        assertInitialForwarded(shootist.getSentRequests().get(0), shootme.getFirstReceivedRequest(),
                target(shootmePort, ListeningPoint.UDP), ListeningPoint.UDP, ListeningPoint.UDP);
        assertInDialogForwarded(shootist.getSentRequests().get(1), shootme.getReceivedRequests().get(1));
        assertEquals("UPDATE on the UAS early dialog", shootme.getToTag(), shootme.getReceivedRequests().get(1).toTag);
        assertInDialogForwarded(shootist.getSentRequests().get(2), shootme.getReceivedRequests().get(2));
        assertInDialogForwarded(shootist.getSentRequests().get(3), shootme.getReceivedRequests().get(3));
        assertUpstream(shootist.getReceivedResponses());
        assertNoIo();
        assertNoTimeouts();
        assertNoDialogTimeouts();
    }

    /** Flow 3: reliable 183 from the UAS, PRACKed by the UAC through the proxy; TCP towards the UAC, UDP towards the UAS. */
    @Test(timeout = 90000)
    public void testReliableProvisionalWithPrack() throws Exception {
        proxy = new Proxy(proxyPort, ListeningPoint.UDP, null);
        shootme = new Shootme(shootmePort, ListeningPoint.UDP);
        shootme.sendReliableProvisional = true;
        shootme.byeDelay = 1000;
        shootist = new Shootist(shootistPort, proxyPort, ListeningPoint.TCP, null);

        shootist.sendInvite(shootmePort, ListeningPoint.UDP);
        assertTrue("INVITE must be answered 200", AssertUntil.assertUntil(shootist.getInviteOkAssertion(), TIMEOUT));
        assertTrue("BYE from the UAS must reach the UAC",
                AssertUntil.assertUntil(shootist.getByeReceivedAssertion(), TIMEOUT));
        assertTrue("UAS must get 200 to its BYE", AssertUntil.assertUntil(shootme.getByeOkAssertion(), TIMEOUT));
        assertNothingLeft();

        assertMessages("UAC responses", shootist.getReceivedResponses(), "100/INVITE", "183/INVITE", "200/PRACK",
                "200/INVITE");
        assertMessages("UAC requests", shootist.getReceivedRequests(), "BYE");
        assertMessages("UAC sent", shootist.getSentRequests(), "INVITE", "PRACK", "ACK");
        assertMessages("proxy requests", proxy.getReceivedRequests(), "INVITE", "PRACK", "ACK", "BYE");
        assertMessages("proxy responses", proxy.getReceivedResponses(), "100/INVITE", "183/INVITE", "200/PRACK",
                "200/INVITE", "200/BYE");
        assertMessages("proxy sent requests", proxy.getSentRequests(), "INVITE", "PRACK", "ACK", "BYE");
        assertMessages("proxy sent responses", proxy.getSentResponses(), "100/INVITE", "183/INVITE", "200/PRACK",
                "200/INVITE", "200/BYE");
        assertMessages("UAS requests", shootme.getReceivedRequests(), "INVITE", "PRACK", "ACK");
        assertMessages("UAS responses", shootme.getReceivedResponses(), "200/BYE");

        assertInitialForwarded(shootist.getSentRequests().get(0), shootme.getFirstReceivedRequest(),
                target(shootmePort, ListeningPoint.UDP), ListeningPoint.TCP, ListeningPoint.UDP);
        MessageRecord reliable = shootist.getResponses(Response.SESSION_PROGRESS, Request.INVITE).get(0);
        assertTrue("183 reaches the UAC with its RSeq", reliable.rseq);
        assertTrue(reliable.require100rel);
        MessageRecord prack = Records.requests(shootme.getReceivedRequests(), Request.PRACK).get(0);
        assertTrue(prack.rack);
        assertEquals("PRACK on the UAS early dialog", shootme.getToTag(), prack.toTag);
        assertInDialogForwarded(shootist.getSentRequests().get(1), prack);
        assertInDialogForwarded(shootme.getSentRequests().get(0), shootist.getReceivedRequests().get(0));
        assertUpstream(shootist.getReceivedResponses());
        assertNoIo();
        assertNoTimeouts();
        assertNoDialogTimeouts();
    }

    /** Flow 4: flow 1 through a stateless proxy. */
    @Test(timeout = 90000)
    public void testRegularFlowWithByeFromUASStateless() throws Exception {
        proxy = new Proxy(proxyPort, ListeningPoint.TCP, null);
        proxy.stateless = true;
        regularFlowWithByeFromUAS(ListeningPoint.TCP, ListeningPoint.TCP);
        assertEquals("stateless", 0, proxy.getTransactionsCreated());
        assertEquals("a stateless proxy makes no response of its own",
                Records.names(proxy.getReceivedResponses()), Records.names(proxy.getSentResponses()));
        assertEquals("the 100 is the one of the UAS, relayed after the INVITE went out",
                Arrays.asList("INVITE", "100/INVITE"), Records.names(proxy.getSent()).subList(0, 2));
    }

    /** Flow 5: CANCEL from the UAC after 183; the 487 of the UAS goes to the UAC. */
    @Test(timeout = 90000)
    public void testCancelFromUAC() throws Exception {
        proxy = new Proxy(proxyPort, ListeningPoint.TCP, null);
        shootme = new Shootme(shootmePort, ListeningPoint.TCP);
        shootme.inviteResponse = 0;
        shootist = new Shootist(shootistPort, proxyPort, ListeningPoint.TCP, null);
        shootist.cancelOnProvisional = true;

        shootist.sendInvite(shootmePort, ListeningPoint.TCP);
        assertTrue("UAC must get the 487", AssertUntil
                .assertUntil(shootist.getResponseAssertion(Response.REQUEST_TERMINATED, Request.INVITE), TIMEOUT));
        assertTrue("CANCEL must reach the UAS",
                AssertUntil.assertUntil(shootme.getReceivedRequestsAssertion(Request.CANCEL, 1), TIMEOUT));
        assertNothingLeft();

        assertMessages("UAC responses", shootist.getReceivedResponses(), "100/INVITE", "183/INVITE", "200/CANCEL",
                "487/INVITE");
        assertMessages("UAC requests", shootist.getReceivedRequests());
        // the ACKs for the 487s stay in the INVITE transactions
        assertMessages("proxy requests", proxy.getReceivedRequests(), "INVITE", "CANCEL");
        assertMessages("proxy responses", proxy.getReceivedResponses(), "100/INVITE", "183/INVITE", "200/CANCEL",
                "487/INVITE");
        assertMessages("proxy sent requests", proxy.getSentRequests(), "INVITE", "CANCEL");
        assertMessages("proxy sent responses", proxy.getSentResponses(), "100/INVITE", "183/INVITE", "200/CANCEL",
                "487/INVITE");
        assertMessages("UAS requests", shootme.getReceivedRequests(), "INVITE", "CANCEL");
        assertMessages("UAS responses", shootme.getReceivedResponses());

        assertInitialForwarded(shootist.getSentRequests().get(0), shootme.getFirstReceivedRequest(),
                target(shootmePort, ListeningPoint.TCP), ListeningPoint.TCP, ListeningPoint.TCP);
        assertEquals("CANCEL on the INVITE branch", shootme.getFirstReceivedRequest().viaBranch,
                shootme.getReceivedRequests().get(1).viaBranch);
        assertEquals("487 of the UAS", shootme.getToTag(),
                shootist.getResponses(Response.REQUEST_TERMINATED, Request.INVITE).get(0).toTag);
        assertEquals("200 CANCEL to the UAC, CANCEL to the UAS, then the 487 once the UAS sent it",
                Arrays.asList("100/INVITE", "INVITE", "183/INVITE", "200/CANCEL", "CANCEL", "487/INVITE"),
                Records.names(proxy.getSent()));
        assertUpstream(shootist.getReceivedResponses());
        assertNoIo();
        assertNoTimeouts();
        assertNoDialogTimeouts();
    }

    /** Flow 6: the UAS never answers after 183; on the proxy timeout the proxy sends CANCEL to the UAS, 408 to the UAC. */
    @Test(timeout = 150000)
    public void testProxyTimeout() throws Exception {
        proxy = new Proxy(proxyPort, ListeningPoint.TCP, null);
        proxy.proxyTimeout = PROXY_TIMEOUT;
        shootme = new Shootme(shootmePort, ListeningPoint.TCP);
        shootme.inviteResponse = 0;
        shootist = new Shootist(shootistPort, proxyPort, ListeningPoint.TCP, null);

        shootist.sendInvite(shootmePort, ListeningPoint.TCP);
        assertTrue("UAC must get the 408", AssertUntil
                .assertUntil(shootist.getResponseAssertion(Response.REQUEST_TIMEOUT, Request.INVITE), PROXY_TIMEOUT_WAIT));
        assertTrue("CANCEL must reach the UAS",
                AssertUntil.assertUntil(shootme.getReceivedRequestsAssertion(Request.CANCEL, 1), TIMEOUT));
        assertNothingLeft();

        assertEquals(1, proxy.getProxyTimeouts());
        assertMessages("UAC responses", shootist.getReceivedResponses(), "100/INVITE", "183/INVITE", "408/INVITE");
        assertMessages("UAC requests", shootist.getReceivedRequests());
        assertMessages("proxy requests", proxy.getReceivedRequests(), "INVITE");
        assertMessages("proxy responses", proxy.getReceivedResponses(), "100/INVITE", "183/INVITE", "200/CANCEL",
                "487/INVITE");
        assertMessages("proxy sent requests", proxy.getSentRequests(), "INVITE", "CANCEL");
        assertMessages("proxy sent responses", proxy.getSentResponses(), "100/INVITE", "183/INVITE", "408/INVITE");
        assertMessages("UAS requests", shootme.getReceivedRequests(), "INVITE", "CANCEL");
        assertMessages("UAS responses", shootme.getReceivedResponses());

        assertInitialForwarded(shootist.getSentRequests().get(0), shootme.getFirstReceivedRequest(),
                target(shootmePort, ListeningPoint.TCP), ListeningPoint.TCP, ListeningPoint.TCP);
        assertEquals("CANCEL on the INVITE branch", shootme.getFirstReceivedRequest().viaBranch,
                shootme.getReceivedRequests().get(1).viaBranch);
        MessageRecord timeout = shootist.getResponses(Response.REQUEST_TIMEOUT, Request.INVITE).get(0);
        assertNotNull(timeout.toTag);
        assertFalse("408 comes from the proxy", shootme.getToTag().equals(timeout.toTag));
        assertEquals("on the timeout CANCEL to the UAS, then 408 to the UAC",
                Arrays.asList("100/INVITE", "INVITE", "183/INVITE", "CANCEL", "408/INVITE"),
                Records.names(proxy.getSent()));
        assertUpstream(shootist.getReceivedResponses());
        assertNoIo();
        assertNoTimeouts();
        assertNoDialogTimeouts();
    }

    /** Flow 7: the first target redirects with 302, the proxy recurses on the Contact. */
    @Test(timeout = 90000)
    public void testRecurseOnRedirect() throws Exception {
        proxy = new Proxy(proxyPort, ListeningPoint.TCP, null, shootmePort);
        shootme = new Shootme(shootmePort, ListeningPoint.TCP);
        shootme.sendSessionProgress = false;
        shootme.inviteResponse = Response.MOVED_TEMPORARILY;
        shootme.redirectPort = shootme2Port;
        shootme2 = new Shootme(shootme2Port, ListeningPoint.TCP);
        shootme2.byeDelay = 1000;
        shootist = new Shootist(shootistPort, proxyPort, ListeningPoint.TCP, null);

        shootist.sendInvite(shootmePort, ListeningPoint.TCP);
        assertTrue("INVITE must be answered 200", AssertUntil.assertUntil(shootist.getInviteOkAssertion(), TIMEOUT));
        assertTrue("BYE from UAS2 must reach the UAC",
                AssertUntil.assertUntil(shootist.getByeReceivedAssertion(), TIMEOUT));
        assertTrue("UAS2 must get 200 to its BYE", AssertUntil.assertUntil(shootme2.getByeOkAssertion(), TIMEOUT));
        assertNothingLeft();

        // the caller does not see the redirect
        assertMessages("UAC responses", shootist.getReceivedResponses(), "100/INVITE", "183/INVITE", "200/INVITE");
        assertMessages("UAC requests", shootist.getReceivedRequests(), "BYE");
        assertMessages("UAC sent", shootist.getSentRequests(), "INVITE", "ACK");
        assertMessages("proxy requests", proxy.getReceivedRequests(), "INVITE", "ACK", "BYE");
        assertMessages("proxy responses", proxy.getReceivedResponses(), "100/INVITE", "302/INVITE", "100/INVITE",
                "183/INVITE", "200/INVITE", "200/BYE");
        assertMessages("proxy sent requests", proxy.getSentRequests(), "INVITE", "INVITE", "ACK", "BYE");
        assertMessages("proxy sent responses", proxy.getSentResponses(), "100/INVITE", "183/INVITE", "200/INVITE",
                "200/BYE");
        assertMessages("UAS1 requests", shootme.getReceivedRequests(), "INVITE");
        assertMessages("UAS1 responses", shootme.getReceivedResponses());
        assertMessages("UAS2 requests", shootme2.getReceivedRequests(), "INVITE", "ACK");
        assertMessages("UAS2 responses", shootme2.getReceivedResponses(), "200/BYE");

        MessageRecord invite = shootist.getSentRequests().get(0);
        assertInitialForwarded(invite, shootme.getFirstReceivedRequest(), target(shootmePort, ListeningPoint.TCP),
                ListeningPoint.TCP, ListeningPoint.TCP);
        // the Contact of the 302 is the new Request-URI
        assertInitialForwarded(invite, shootme2.getFirstReceivedRequest(), target(shootme2Port, ListeningPoint.TCP),
                ListeningPoint.TCP, ListeningPoint.TCP);
        assertFalse("one branch per target",
                shootme.getFirstReceivedRequest().viaBranch.equals(shootme2.getFirstReceivedRequest().viaBranch));
        assertEquals("200 from UAS2", shootme2.getToTag(), shootist.getAnsweredTag());
        assertUpstream(shootist.getReceivedResponses());
        assertNoIo();
        assertNoTimeouts();
        assertNoDialogTimeouts();
    }

    /** Flow 8: parallel fork, both UASes send 183, UAS1 answers, the proxy cancels UAS2. */
    @Test(timeout = 150000)
    public void testParallelForkFirstAnswers() throws Exception {
        proxy = new Proxy(proxyPort, ListeningPoint.TCP, null, shootmePort, shootme2Port);
        shootme = new Shootme(shootmePort, ListeningPoint.TCP);
        shootme.okDelay = 1000;
        shootme.byeDelay = 1000;
        shootme2 = new Shootme(shootme2Port, ListeningPoint.TCP);
        shootme2.progressDelay = 300;
        shootme2.inviteResponse = 0;
        shootist = new Shootist(shootistPort, proxyPort, ListeningPoint.TCP, forkingProperties());

        shootist.sendInvite(shootmePort, ListeningPoint.TCP);
        assertTrue("INVITE must be answered 200", AssertUntil.assertUntil(shootist.getInviteOkAssertion(), TIMEOUT));
        assertTrue("CANCEL must reach UAS2",
                AssertUntil.assertUntil(shootme2.getReceivedRequestsAssertion(Request.CANCEL, 1), TIMEOUT));
        assertTrue("BYE from UAS1 must reach the UAC",
                AssertUntil.assertUntil(shootist.getByeReceivedAssertion(), TIMEOUT));
        assertTrue("UAS1 must get 200 to its BYE", AssertUntil.assertUntil(shootme.getByeOkAssertion(), TIMEOUT));
        assertNothingLeft(EARLY_CLEANUP);

        assertMessages("UAC responses", shootist.getReceivedResponses(), "100/INVITE", "183/INVITE", "183/INVITE",
                "200/INVITE");
        assertMessages("UAC requests", shootist.getReceivedRequests(), "BYE");
        assertMessages("UAC sent", shootist.getSentRequests(), "INVITE", "ACK");
        assertMessages("proxy requests", proxy.getReceivedRequests(), "INVITE", "ACK", "BYE");
        // the forks answer in parallel
        assertMessagesAnyOrder("proxy responses", proxy.getReceivedResponses(), "100/INVITE", "100/INVITE",
                "183/INVITE", "183/INVITE", "200/INVITE", "200/CANCEL", "487/INVITE", "200/BYE");
        assertMessages("proxy sent requests", proxy.getSentRequests(), "INVITE", "INVITE", "CANCEL", "ACK", "BYE");
        assertMessages("proxy sent responses", proxy.getSentResponses(), "100/INVITE", "183/INVITE", "183/INVITE",
                "200/INVITE", "200/BYE");
        assertMessages("UAS1 requests", shootme.getReceivedRequests(), "INVITE", "ACK");
        assertMessages("UAS1 responses", shootme.getReceivedResponses(), "200/BYE");
        assertMessages("UAS2 requests", shootme2.getReceivedRequests(), "INVITE", "CANCEL");
        assertMessages("UAS2 responses", shootme2.getReceivedResponses());

        assertForks();
        List<MessageRecord> provisionals = shootist.getResponses(Response.SESSION_PROGRESS, Request.INVITE);
        assertEquals("183 of UAS1 first", shootme.getToTag(), provisionals.get(0).toTag);
        assertEquals("183 of UAS2", shootme2.getToTag(), provisionals.get(1).toTag);
        assertEquals("200 from UAS1", shootme.getToTag(), shootist.getAnsweredTag());
        assertEquals("200 to the UAC, then CANCEL to UAS2",
                Arrays.asList("100/INVITE", "INVITE", "INVITE", "183/INVITE", "183/INVITE", "200/INVITE", "CANCEL"),
                Records.names(proxy.getSent()).subList(0, 7));
        assertTrue("UAC must see the early state timeout of the losing fork " + shootist.getDialogTimeoutReasons(),
                shootist.getDialogTimeoutReasons().contains(DialogTimeoutEvent.Reason.EarlyStateTimeout));
        assertUpstream(shootist.getReceivedResponses());
        assertNoIo();
        assertNoTimeouts();
    }

    /** Flow 9: parallel fork, UAS1 404, then UAS2 503; the best response, 404, goes to the UAC. */
    @Test(timeout = 90000)
    public void testParallelForkBestResponse() throws Exception {
        proxy = new Proxy(proxyPort, ListeningPoint.TCP, null, shootmePort, shootme2Port);
        shootme = new Shootme(shootmePort, ListeningPoint.TCP);
        shootme.sendSessionProgress = false;
        shootme.inviteResponse = Response.NOT_FOUND;
        shootme2 = new Shootme(shootme2Port, ListeningPoint.TCP);
        shootme2.sendSessionProgress = false;
        shootme2.inviteResponse = Response.SERVICE_UNAVAILABLE;
        shootme2.okDelay = 1000;
        shootist = new Shootist(shootistPort, proxyPort, ListeningPoint.TCP, null);

        shootist.sendInvite(shootmePort, ListeningPoint.TCP);
        assertTrue("UAC must get the 404",
                AssertUntil.assertUntil(shootist.getResponseAssertion(Response.NOT_FOUND, Request.INVITE), TIMEOUT));
        assertNothingLeft();

        // the ACKs for the non-2xx stay in the INVITE transactions
        assertMessages("UAC responses", shootist.getReceivedResponses(), "100/INVITE", "404/INVITE");
        assertMessages("UAC requests", shootist.getReceivedRequests());
        assertMessages("proxy requests", proxy.getReceivedRequests(), "INVITE");
        assertMessagesAnyOrder("proxy responses", proxy.getReceivedResponses(), "100/INVITE", "100/INVITE",
                "404/INVITE", "503/INVITE");
        assertEquals("404 first", "404/INVITE", Records.names(proxy.getReceivedResponses()).get(2));
        assertMessages("proxy sent requests", proxy.getSentRequests(), "INVITE", "INVITE");
        assertMessages("proxy sent responses", proxy.getSentResponses(), "100/INVITE", "404/INVITE");
        assertMessages("UAS1 requests", shootme.getReceivedRequests(), "INVITE");
        assertMessages("UAS2 requests", shootme2.getReceivedRequests(), "INVITE");

        assertForks();
        assertEquals("404 of UAS1 as it came", shootme.getToTag(),
                shootist.getResponses(Response.NOT_FOUND, Request.INVITE).get(0).toTag);
        MessageRecord serviceUnavailable = Records
                .responses(proxy.getReceivedResponses(), Response.SERVICE_UNAVAILABLE, Request.INVITE).get(0);
        MessageRecord notFound = Records.responses(proxy.getSentResponses(), Response.NOT_FOUND, Request.INVITE)
                .get(0);
        assertTrue("the proxy waits for the other branch", notFound.time > serviceUnavailable.time);
        assertUpstream(shootist.getReceivedResponses());
        assertNoIo();
        assertNoTimeouts();
        assertNoDialogTimeouts();
    }

    /** Flow 10: parallel fork without CANCEL; UAS1 answers, UAS2 answers later, the UAC keeps both calls. */
    @Test(timeout = 90000)
    public void testNoCancelForkWithLate200FromSecondUAS() throws Exception {
        proxy = new Proxy(proxyPort, ListeningPoint.TCP, null, shootmePort, shootme2Port);
        proxy.noCancel = true;
        shootme = new Shootme(shootmePort, ListeningPoint.TCP);
        shootme.okDelay = 1000;
        shootme.byeDelay = 3000;
        shootme2 = new Shootme(shootme2Port, ListeningPoint.TCP);
        shootme2.progressDelay = 300;
        shootme2.okDelay = 2500;
        shootist = new Shootist(shootistPort, proxyPort, ListeningPoint.TCP, forkingProperties());
        shootist.forkedByeDelay = 500;

        shootist.sendInvite(shootmePort, ListeningPoint.TCP);
        assertTrue("INVITE must be answered 200", AssertUntil.assertUntil(shootist.getInviteOkAssertion(), TIMEOUT));
        assertTrue("BYE from the UAC must reach UAS2", AssertUntil.assertUntil(shootme2.getByeAssertion(), TIMEOUT));
        assertTrue("UAC must get 200 to its BYE", AssertUntil.assertUntil(shootist.getByeOkAssertion(), TIMEOUT));
        assertTrue("BYE from UAS1 must reach the UAC",
                AssertUntil.assertUntil(shootist.getByeReceivedAssertion(), TIMEOUT));
        assertTrue("UAS1 must get 200 to its BYE", AssertUntil.assertUntil(shootme.getByeOkAssertion(), TIMEOUT));
        assertNothingLeft();

        assertEquals("both forks answered the UAC", 1, shootist.getForkedOksSeen());
        assertMessages("UAC responses", shootist.getReceivedResponses(), "100/INVITE", "183/INVITE", "183/INVITE",
                "200/INVITE", "200/INVITE", "200/BYE");
        assertMessages("UAC requests", shootist.getReceivedRequests(), "BYE");
        assertMessages("UAC sent", shootist.getSentRequests(), "INVITE", "ACK", "ACK", "BYE");
        assertMessages("proxy requests", proxy.getReceivedRequests(), "INVITE", "ACK", "ACK", "BYE", "BYE");
        assertMessagesAnyOrder("proxy responses", proxy.getReceivedResponses(), "100/INVITE", "100/INVITE",
                "183/INVITE", "183/INVITE", "200/INVITE", "200/INVITE", "200/BYE", "200/BYE");
        assertMessages("proxy sent requests", proxy.getSentRequests(), "INVITE", "INVITE", "ACK", "ACK", "BYE",
                "BYE");
        assertMessages("proxy sent responses", proxy.getSentResponses(), "100/INVITE", "183/INVITE", "183/INVITE",
                "200/INVITE", "200/INVITE", "200/BYE", "200/BYE");
        assertMessages("UAS1 requests", shootme.getReceivedRequests(), "INVITE", "ACK");
        assertMessages("UAS1 responses", shootme.getReceivedResponses(), "200/BYE");
        assertMessages("UAS2 requests", shootme2.getReceivedRequests(), "INVITE", "ACK", "BYE");
        assertMessages("UAS2 responses", shootme2.getReceivedResponses());

        assertForks();
        List<MessageRecord> oks = shootist.getResponses(Response.OK, Request.INVITE);
        assertEquals("200 of UAS1 first", shootme.getToTag(), oks.get(0).toTag);
        assertEquals("then 200 of UAS2", shootme2.getToTag(), oks.get(1).toTag);
        assertEquals("BYE to UAS2 on its own dialog", shootme2.getToTag(),
                Records.requests(shootme2.getReceivedRequests(), Request.BYE).get(0).toTag);
        assertUpstream(shootist.getReceivedResponses());
        assertNoIo();
        assertNoTimeouts();
        assertNoDialogTimeouts();
    }

    /** Flow 11: sequential search; UAS1 sends 183 and nothing more, on the proxy timeout UAS2 is tried and answers. */
    @Test(timeout = 180000)
    public void testSequentialForkFirstTimesOut() throws Exception {
        proxy = new Proxy(proxyPort, ListeningPoint.TCP, null, shootmePort, shootme2Port);
        proxy.sequential = true;
        proxy.proxyTimeout = PROXY_TIMEOUT;
        shootme = new Shootme(shootmePort, ListeningPoint.TCP);
        shootme.inviteResponse = 0;
        shootme2 = new Shootme(shootme2Port, ListeningPoint.TCP);
        shootme2.byeDelay = 1000;
        shootist = new Shootist(shootistPort, proxyPort, ListeningPoint.TCP, forkingProperties());

        shootist.sendInvite(shootmePort, ListeningPoint.TCP);
        assertTrue("INVITE must be answered 200",
                AssertUntil.assertUntil(shootist.getInviteOkAssertion(), PROXY_TIMEOUT_WAIT));
        assertTrue("BYE from UAS2 must reach the UAC",
                AssertUntil.assertUntil(shootist.getByeReceivedAssertion(), TIMEOUT));
        assertTrue("UAS2 must get 200 to its BYE", AssertUntil.assertUntil(shootme2.getByeOkAssertion(), TIMEOUT));
        assertNothingLeft(EARLY_CLEANUP);

        assertEquals(1, proxy.getProxyTimeouts());
        assertMessages("UAC responses", shootist.getReceivedResponses(), "100/INVITE", "183/INVITE", "183/INVITE",
                "200/INVITE");
        assertMessages("UAC requests", shootist.getReceivedRequests(), "BYE");
        assertMessages("UAC sent", shootist.getSentRequests(), "INVITE", "ACK");
        assertMessages("proxy requests", proxy.getReceivedRequests(), "INVITE", "ACK", "BYE");
        // UAS1 finishes while UAS2 starts
        assertMessagesAnyOrder("proxy responses", proxy.getReceivedResponses(), "100/INVITE", "183/INVITE",
                "200/CANCEL", "487/INVITE", "100/INVITE", "183/INVITE", "200/INVITE", "200/BYE");
        assertMessages("proxy sent requests", proxy.getSentRequests(), "INVITE", "CANCEL", "INVITE", "ACK", "BYE");
        assertMessages("proxy sent responses", proxy.getSentResponses(), "100/INVITE", "183/INVITE", "183/INVITE",
                "200/INVITE", "200/BYE");
        assertMessages("UAS1 requests", shootme.getReceivedRequests(), "INVITE", "CANCEL");
        assertMessages("UAS1 responses", shootme.getReceivedResponses());
        assertMessages("UAS2 requests", shootme2.getReceivedRequests(), "INVITE", "ACK");
        assertMessages("UAS2 responses", shootme2.getReceivedResponses(), "200/BYE");

        assertForks();
        assertEquals("200 from UAS2", shootme2.getToTag(), shootist.getAnsweredTag());
        assertEquals("on the timeout CANCEL to UAS1, then INVITE to UAS2",
                Arrays.asList("100/INVITE", "INVITE", "183/INVITE", "CANCEL", "INVITE"),
                Records.names(proxy.getSent()).subList(0, 5));
        assertTrue("UAC must see the early state timeout of UAS1 " + shootist.getDialogTimeoutReasons(),
                shootist.getDialogTimeoutReasons().contains(DialogTimeoutEvent.Reason.EarlyStateTimeout));
        assertUpstream(shootist.getReceivedResponses());
        assertNoIo();
        assertNoTimeouts();
    }

    /** Flow 12: INVITE challenged with 407, a REGISTER answers the challenge, then flow 1 with credentials. */
    @Test(timeout = 90000)
    public void testAuthenticatedFlowWithByeFromUAS() throws Exception {
        proxy = new Proxy(proxyPort, ListeningPoint.TCP, null);
        proxy.realm = PROXY_REALM;
        proxy.username = Shootist.USERNAME;
        proxy.password = Shootist.PASSWORD;
        shootme = new Shootme(shootmePort, ListeningPoint.TCP);
        shootme.byeDelay = 1000;
        shootist = new Shootist(shootistPort, proxyPort, ListeningPoint.TCP, null);
        shootist.registerOnChallenge = true;

        shootist.sendInvite(shootmePort, ListeningPoint.TCP);
        assertTrue("INVITE must be answered 200", AssertUntil.assertUntil(shootist.getInviteOkAssertion(), TIMEOUT));
        assertTrue("BYE from the UAS must reach the UAC",
                AssertUntil.assertUntil(shootist.getByeReceivedAssertion(), TIMEOUT));
        assertTrue("UAS must get 200 to its BYE", AssertUntil.assertUntil(shootme.getByeOkAssertion(), TIMEOUT));
        assertNothingLeft();

        assertMessages("UAC responses", shootist.getReceivedResponses(), "100/INVITE", "407/INVITE", "200/REGISTER",
                "100/INVITE", "183/INVITE", "200/INVITE");
        assertMessages("UAC requests", shootist.getReceivedRequests(), "BYE");
        assertMessages("UAC sent", shootist.getSentRequests(), "INVITE", "REGISTER", "INVITE", "ACK");
        assertMessages("proxy requests", proxy.getReceivedRequests(), "INVITE", "REGISTER", "INVITE", "ACK", "BYE");
        assertMessages("proxy responses", proxy.getReceivedResponses(), "100/INVITE", "183/INVITE", "200/INVITE",
                "200/BYE");
        assertMessages("proxy sent requests", proxy.getSentRequests(), "INVITE", "ACK", "BYE");
        assertMessages("proxy sent responses", proxy.getSentResponses(), "100/INVITE", "407/INVITE", "200/REGISTER",
                "100/INVITE", "183/INVITE", "200/INVITE", "200/BYE");
        assertMessages("UAS requests", shootme.getReceivedRequests(), "INVITE", "ACK");
        assertMessages("UAS responses", shootme.getReceivedResponses(), "200/BYE");

        ProxyAuthenticateHeader challenge = shootist.getChallenge();
        assertNotNull("407 carries the challenge", challenge);
        assertEquals("the proxy challenges for its own host", PROXY_REALM, challenge.getRealm());
        assertNotNull(challenge.getNonce());
        assertFalse(challenge.isStale());
        MessageRecord challenged = shootist.getSentRequests().get(0);
        MessageRecord register = shootist.getSentRequests().get(1);
        MessageRecord invite = shootist.getSentRequests().get(2);
        assertFalse(challenged.proxyAuthorization);
        assertTrue("REGISTER carries the credentials", register.proxyAuthorization);
        assertEquals("REGISTER for the calling AOR", challenged.fromUri, register.fromUri);
        assertFalse("the second INVITE is a new call", challenged.callId.equals(invite.callId));
        assertTrue("the second INVITE carries the credentials", invite.proxyAuthorization);
        MessageRecord forwarded = shootme.getFirstReceivedRequest();
        assertFalse("the proxy keeps its own credentials", forwarded.proxyAuthorization);
        assertInitialForwarded(invite, forwarded, target(shootmePort, ListeningPoint.TCP), ListeningPoint.TCP,
                ListeningPoint.TCP);
        assertUpstream(shootist.getReceivedResponses());
        assertNoIo();
        assertNoTimeouts();
        assertNoDialogTimeouts();
    }

    /**
     * Flow 13: REGISTER through the proxy as outbound proxy, forwarded with Path; the registrar
     * challenges with 401, the REGISTER with credentials gets 200. Then flow 1 from the
     * registrar towards the registered UA.
     */
    @Test(timeout = 90000)
    public void testRegisterWithPathThenFlowTowardsRegisteredUA() throws Exception {
        proxy = new Proxy(proxyPort, ListeningPoint.TCP, null);
        proxy.addPath = true;
        // the registrar is on the left, the UA on the right; the UA reaches the registrar through its outbound proxy
        shootist = new Shootist(shootistPort, proxyPort, ListeningPoint.TCP, null);
        Properties outboundProxy = new Properties();
        outboundProxy.setProperty("javax.sip.OUTBOUND_PROXY", "127.0.0.1:" + proxyPort + "/" + ListeningPoint.TCP);
        outboundProxy.setProperty("javax.sip.ROUTER_PATH", OutboundProxyRouter.class.getName());
        outboundProxy.setProperty("javax.sip.USE_ROUTER_FOR_ALL_URIS", "true");
        shootme = new Shootme(shootmePort, ListeningPoint.TCP, outboundProxy);
        shootme.byeDelay = 1000;

        shootme.sendRegister(shootistPort);
        assertTrue("UA must get 200 to its REGISTER",
                AssertUntil.assertUntil(shootme.getResponseAssertion(Response.OK, Request.REGISTER), TIMEOUT));
        shootist.sendInviteToBinding();
        assertTrue("INVITE must be answered 200", AssertUntil.assertUntil(shootist.getInviteOkAssertion(), TIMEOUT));
        assertTrue("BYE from the UA must reach the registrar",
                AssertUntil.assertUntil(shootist.getByeReceivedAssertion(), TIMEOUT));
        assertTrue("UA must get 200 to its BYE", AssertUntil.assertUntil(shootme.getByeOkAssertion(), TIMEOUT));
        assertNothingLeft();

        assertMessages("registrar requests", shootist.getReceivedRequests(), "REGISTER", "REGISTER", "BYE");
        assertMessages("registrar responses", shootist.getReceivedResponses(), "100/INVITE", "183/INVITE",
                "200/INVITE");
        assertMessages("registrar sent", shootist.getSentRequests(), "INVITE", "ACK");
        assertMessages("proxy requests", proxy.getReceivedRequests(), "REGISTER", "REGISTER", "INVITE", "ACK", "BYE");
        assertMessages("proxy responses", proxy.getReceivedResponses(), "401/REGISTER", "200/REGISTER",
                "100/INVITE", "183/INVITE", "200/INVITE", "200/BYE");
        assertMessages("proxy sent requests", proxy.getSentRequests(), "REGISTER", "REGISTER", "INVITE", "ACK",
                "BYE");
        assertMessages("proxy sent responses", proxy.getSentResponses(), "401/REGISTER", "200/REGISTER",
                "100/INVITE", "183/INVITE", "200/INVITE", "200/BYE");
        assertMessages("UA requests", shootme.getReceivedRequests(), "INVITE", "ACK");
        assertMessages("UA responses", shootme.getReceivedResponses(), "401/REGISTER", "200/REGISTER", "200/BYE");
        assertMessages("UA sent", shootme.getSentRequests(), "REGISTER", "REGISTER", "BYE");

        // the proxy leaves the Route to the registrar, it is not its own
        MessageRecord sentRegister = shootme.getSentRequests().get(0);
        assertUris("REGISTER routed to the registrar", Collections.singletonList(route(shootistPort,
                ListeningPoint.TCP)), sentRegister.routes);
        MessageRecord register = shootist.getReceivedRequests().get(0);
        assertForwarded(sentRegister, register, sentRegister.requestUri);
        assertUris("Path of the proxy", Collections.singletonList(proxyUri(ListeningPoint.TCP)), register.paths);
        assertTrue("Record-Route is for dialogs", register.recordRoutes.isEmpty());
        assertNull(register.authorizationResponse);
        MessageRecord sentAuthRegister = shootme.getSentRequests().get(1);
        MessageRecord authRegister = shootist.getReceivedRequests().get(1);
        assertForwarded(sentAuthRegister, authRegister, sentAuthRegister.requestUri);
        assertEquals("REGISTER again on the same Call-ID", sentRegister.callId, sentAuthRegister.callId);
        assertUris("Path of the proxy", Collections.singletonList(proxyUri(ListeningPoint.TCP)), authRegister.paths);
        assertNotNull(sentAuthRegister.authorizationResponse);
        assertEquals("credentials for the registrar pass as they are", sentAuthRegister.authorizationResponse,
                authRegister.authorizationResponse);

        MessageRecord invite = shootist.getSentRequests().get(0);
        assertEquals("INVITE to the registered Contact", sentRegister.contact, invite.requestUri);
        assertUris("INVITE routed by the Path", Collections.singletonList(proxyUri(ListeningPoint.TCP)),
                invite.routes);
        assertInitialForwarded(invite, shootme.getFirstReceivedRequest(), invite.requestUri, ListeningPoint.TCP,
                ListeningPoint.TCP);
        assertUpstream(shootist.getReceivedResponses());
        assertNoIo();
        assertNoTimeouts();
        assertNoDialogTimeouts();
    }

    /** flows 1 and 4 */
    private void regularFlowWithByeFromUAS(String uacTransport, String uasTransport) throws Exception {
        shootme = new Shootme(shootmePort, uasTransport);
        shootme.byeDelay = 1000;
        shootist = new Shootist(shootistPort, proxyPort, uacTransport, null);

        shootist.sendInvite(shootmePort, uasTransport);
        assertTrue("INVITE must be answered 200", AssertUntil.assertUntil(shootist.getInviteOkAssertion(), TIMEOUT));
        assertTrue("BYE from the UAS must reach the UAC",
                AssertUntil.assertUntil(shootist.getByeReceivedAssertion(), TIMEOUT));
        assertTrue("UAS must get 200 to its BYE", AssertUntil.assertUntil(shootme.getByeOkAssertion(), TIMEOUT));
        assertNothingLeft();

        assertMessages("UAC responses", shootist.getReceivedResponses(), "100/INVITE", "183/INVITE", "200/INVITE");
        assertMessages("UAC requests", shootist.getReceivedRequests(), "BYE");
        assertMessages("UAC sent", shootist.getSentRequests(), "INVITE", "ACK");
        assertMessages("proxy requests", proxy.getReceivedRequests(), "INVITE", "ACK", "BYE");
        assertMessages("proxy responses", proxy.getReceivedResponses(), "100/INVITE", "183/INVITE", "200/INVITE",
                "200/BYE");
        assertMessages("proxy sent requests", proxy.getSentRequests(), "INVITE", "ACK", "BYE");
        assertMessages("proxy sent responses", proxy.getSentResponses(), "100/INVITE", "183/INVITE", "200/INVITE",
                "200/BYE");
        assertMessages("UAS requests", shootme.getReceivedRequests(), "INVITE", "ACK");
        assertMessages("UAS responses", shootme.getReceivedResponses(), "200/BYE");

        assertInitialForwarded(shootist.getSentRequests().get(0), shootme.getFirstReceivedRequest(),
                target(shootmePort, uasTransport), uacTransport, uasTransport);
        assertInDialogForwarded(shootist.getSentRequests().get(1), shootme.getReceivedRequests().get(1));
        assertInDialogForwarded(shootme.getSentRequests().get(0), shootist.getReceivedRequests().get(0));
        assertEquals("200 from the UAS", shootme.getToTag(), shootist.getAnsweredTag());
        assertUpstream(shootist.getReceivedResponses());
        assertNoIo();
        assertNoTimeouts();
        assertNoDialogTimeouts();
    }

    /** the UAC keeps one early dialog per fork until its early state timer fires */
    private static Properties forkingProperties() {
        Properties properties = new Properties();
        properties.setProperty("gov.nist.javax.sip.MAX_FORK_TIME_SECONDS", "32");
        properties.setProperty("gov.nist.javax.sip.EARLY_DIALOG_TIMEOUT_SECONDS",
                Integer.toString(EARLY_DIALOG_TIMEOUT));
        return properties;
    }

    /** both forks: the UAC's call, each with its own branch and its target as Request-URI */
    private void assertForks() {
        MessageRecord invite = shootist.getSentRequests().get(0);
        MessageRecord fork1 = shootme.getFirstReceivedRequest();
        MessageRecord fork2 = shootme2.getFirstReceivedRequest();
        assertInitialForwarded(invite, fork1, target(shootmePort, ListeningPoint.TCP), ListeningPoint.TCP,
                ListeningPoint.TCP);
        assertInitialForwarded(invite, fork2, target(shootme2Port, ListeningPoint.TCP), ListeningPoint.TCP,
                ListeningPoint.TCP);
        assertFalse("one branch per fork", fork1.viaBranch.equals(fork2.viaBranch));
    }

    private static void assertMessages(String what, List<MessageRecord> records, String... expected) {
        assertEquals(what, Arrays.asList(expected), Records.names(records));
    }

    private static void assertMessagesAnyOrder(String what, List<MessageRecord> records, String... expected) {
        List<String> expectedNames = new ArrayList<String>(Arrays.asList(expected));
        List<String> names = Records.names(records);
        Collections.sort(expectedNames);
        Collections.sort(names);
        assertEquals(what, expectedNames, names);
    }

    /** initial INVITE: the target as Request-URI, Record-Route of the proxy on top, two when the transport changes */
    private void assertInitialForwarded(MessageRecord in, MessageRecord out, String requestUri, String inTransport,
            String outTransport) {
        assertForwarded(in, out, requestUri);
        assertNull(out.toTag);
        List<String> recordRoutes = new ArrayList<String>();
        recordRoutes.add(proxyUri(outTransport));
        if (!outTransport.equalsIgnoreCase(inTransport)) {
            recordRoutes.add(proxyUri(inTransport));
        }
        recordRoutes.addAll(in.recordRoutes);
        assertUris("Record-Route of the proxy", recordRoutes, out.recordRoutes);
    }

    /** request inside a dialog: the Request-URI stays, the Record-Route too */
    private void assertInDialogForwarded(MessageRecord in, MessageRecord out) {
        assertForwarded(in, out, in.requestUri);
        assertEquals(in.recordRoutes, out.recordRoutes);
    }

    /** same call, tags and CSeq, proxy Via on top, Max-Forwards down, own Routes out, nothing pushed */
    private void assertForwarded(MessageRecord in, MessageRecord out, String requestUri) {
        assertNotNull(in);
        assertNotNull(out);
        assertEquals(in.method, out.method);
        assertEquals(in.callId, out.callId);
        assertEquals(in.fromTag, out.fromTag);
        assertEquals(in.toTag, out.toTag);
        assertEquals(in.cseq, out.cseq);
        assertTrue("Request-URI expected " + requestUri + " but was " + out.requestUri,
                requestUri.equalsIgnoreCase(out.requestUri));
        assertEquals("Via of the proxy on top", "127.0.0.1:" + proxyPort, out.viaSentBy);
        assertEquals("incoming Vias below", in.viaSentBys, out.viaSentBys.subList(1, out.viaSentBys.size()));
        assertFalse("own branch", in.viaBranch.equals(out.viaBranch));
        assertEquals("Max-Forwards", in.maxForwards - 1, out.maxForwards);
        List<String> routes = new ArrayList<String>(in.routes);
        while (!routes.isEmpty() && routes.get(0).startsWith("sip:127.0.0.1:" + proxyPort + ";")) {
            routes.remove(0);
        }
        assertUris("Routes", routes, out.routes);
    }

    /** corsac lowercases the transport parameter, the expected URIs carry the ListeningPoint constant */
    private static void assertUris(String what, List<String> expected, List<String> actual) {
        String message = what + " expected " + expected + " but was " + actual;
        assertEquals(message, expected.size(), actual.size());
        for (int i = 0; i < expected.size(); i++) {
            assertTrue(message, expected.get(i).equalsIgnoreCase(actual.get(i)));
        }
    }

    /** responses reach the UAC with its own Via only */
    private void assertUpstream(List<MessageRecord> responses) {
        synchronized (responses) {
            for (MessageRecord response : responses) {
                assertEquals("Via of the proxy removed " + response, Collections.singletonList(
                        "127.0.0.1:" + shootistPort), response.viaSentBys);
            }
        }
    }

    private String proxyUri(String transport) {
        return route(proxyPort, transport);
    }

    private static String route(int port, String transport) {
        return "sip:127.0.0.1:" + port + ";transport=" + transport + ";lr";
    }

    private static String target(int port, String transport) {
        return "sip:callee@127.0.0.1:" + port + ";transport=" + transport;
    }

    private void assertNoIo() {
        assertFalse("IOException on UAC", shootist.isIoExceptionSeen());
        assertFalse("IOException on proxy", proxy.isIoExceptionSeen());
        assertFalse("IOException on UAS", shootme.isIoExceptionSeen());
        if (shootme2 != null) {
            assertFalse("IOException on UAS2", shootme2.isIoExceptionSeen());
        }
    }

    private void assertNoTimeouts() {
        assertEquals("transaction timeouts on UAC", 0, shootist.getTimeoutEvents());
        assertEquals("transaction timeouts on proxy", 0, proxy.getTimeoutEvents());
        assertEquals("transaction timeouts on UAS", 0, shootme.getTimeoutEvents());
        if (shootme2 != null) {
            assertEquals("transaction timeouts on UAS2", 0, shootme2.getTimeoutEvents());
        }
    }

    private void assertNoDialogTimeouts() {
        assertTrue("dialog timeouts on UAC " + shootist.getDialogTimeoutReasons(),
                shootist.getDialogTimeoutReasons().isEmpty());
        assertTrue("dialog timeouts on proxy " + proxy.getDialogTimeoutReasons(),
                proxy.getDialogTimeoutReasons().isEmpty());
        assertTrue("dialog timeouts on UAS " + shootme.getDialogTimeoutReasons(),
                shootme.getDialogTimeoutReasons().isEmpty());
        if (shootme2 != null) {
            assertTrue("dialog timeouts on UAS2 " + shootme2.getDialogTimeoutReasons(),
                    shootme2.getDialogTimeoutReasons().isEmpty());
        }
    }

    private void assertNothingLeft() throws Exception {
        assertNothingLeft(CLEANUP);
    }

    /** no transactions and no dialogs left anywhere, and nothing comes or goes for LINGER after that */
    private void assertNothingLeft(int cleanup) throws Exception {
        assertClean(cleanup);
        // checking linger
        String before = messageCounts();
        Thread.sleep(LINGER);
        assertEquals("messages after the call", before, messageCounts());
        assertClean(0);
    }

    /** cleanup = 0: clean right now */
    private void assertClean(int cleanup) throws Exception {
        boolean uacClean = clean(shootist.getNoTransactionsAssertion(), cleanup)
                && clean(shootist.getNoDialogsAssertion(), cleanup);
        assertTrue("left on UAC, client/server/dialogs " + shootist.getClientTransactionTableSize() + "/"
                + shootist.getServerTransactionTableSize() + "/" + shootist.getDialogCount(), uacClean);
        boolean proxyClean = clean(proxy.getNoTransactionsAssertion(), cleanup)
                && clean(proxy.getNoDialogsAssertion(), cleanup);
        assertTrue("left on proxy, client/server/dialogs " + proxy.getClientTransactionTableSize() + "/"
                + proxy.getServerTransactionTableSize() + "/" + proxy.getDialogCount(), proxyClean);
        boolean uasClean = clean(shootme.getNoTransactionsAssertion(), cleanup)
                && clean(shootme.getNoDialogsAssertion(), cleanup);
        assertTrue("left on UAS, client/server/dialogs " + shootme.getClientTransactionTableSize() + "/"
                + shootme.getServerTransactionTableSize() + "/" + shootme.getDialogCount(), uasClean);
        if (shootme2 != null) {
            boolean uas2Clean = clean(shootme2.getNoTransactionsAssertion(), cleanup)
                    && clean(shootme2.getNoDialogsAssertion(), cleanup);
            assertTrue("left on UAS2, client/server/dialogs " + shootme2.getClientTransactionTableSize() + "/"
                    + shootme2.getServerTransactionTableSize() + "/" + shootme2.getDialogCount(), uas2Clean);
        }
    }

    /** AssertUntil does not look at all with no time to wait */
    private static boolean clean(TestAssertion assertion, int cleanup) throws Exception {
        return cleanup > 0 ? AssertUntil.assertUntil(assertion, cleanup) : assertion.assertCondition();
    }

    /** every message each party got or sent so far, retransmissions included */
    private String messageCounts() {
        StringBuilder counts = new StringBuilder();
        counts.append("UAC got ").append(shootist.getReceivedRequests().size()).append(" requests, ")
                .append(shootist.getReceivedResponses().size()).append(" responses, sent ")
                .append(shootist.getSentRequests().size()).append(" requests; proxy got ")
                .append(proxy.getReceivedRequests().size()).append(" requests, ")
                .append(proxy.getReceivedResponses().size()).append(" responses, sent ")
                .append(proxy.getSent().size()).append(" messages; UAS got ")
                .append(shootme.getReceivedRequests().size()).append(" requests, ")
                .append(shootme.getReceivedResponses().size()).append(" responses, sent ")
                .append(shootme.getSentRequests().size()).append(" requests");
        if (shootme2 != null) {
            counts.append("; UAS2 got ").append(shootme2.getReceivedRequests().size()).append(" requests, ")
                    .append(shootme2.getReceivedResponses().size()).append(" responses, sent ")
                    .append(shootme2.getSentRequests().size()).append(" requests");
        }
        return counts.toString();
    }
}
