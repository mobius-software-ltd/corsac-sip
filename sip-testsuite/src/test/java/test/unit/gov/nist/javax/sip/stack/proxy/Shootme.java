package test.unit.gov.nist.javax.sip.stack.proxy;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.Random;
import java.util.Timer;
import java.util.TimerTask;

import javax.sip.ClientTransaction;
import javax.sip.Dialog;
import javax.sip.DialogTerminatedEvent;
import javax.sip.IOExceptionEvent;
import javax.sip.ListeningPoint;
import javax.sip.RequestEvent;
import javax.sip.ResponseEvent;
import javax.sip.ServerTransaction;
import javax.sip.SipProvider;
import javax.sip.SipStack;
import javax.sip.TimeoutEvent;
import javax.sip.TransactionTerminatedEvent;
import javax.sip.address.Address;
import javax.sip.address.AddressFactory;
import javax.sip.address.SipURI;
import javax.sip.address.URI;
import javax.sip.header.AuthorizationHeader;
import javax.sip.header.CSeqHeader;
import javax.sip.header.CallIdHeader;
import javax.sip.header.ContactHeader;
import javax.sip.header.FromHeader;
import javax.sip.header.HeaderFactory;
import javax.sip.header.ToHeader;
import javax.sip.header.ViaHeader;
import javax.sip.header.WWWAuthenticateHeader;
import javax.sip.message.MessageFactory;
import javax.sip.message.Request;
import javax.sip.message.Response;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import gov.nist.javax.sip.DialogTimeoutEvent;
import gov.nist.javax.sip.ResponseEventExt;
import gov.nist.javax.sip.SipListenerExt;
import gov.nist.javax.sip.SipStackImpl;
import gov.nist.javax.sip.TransactionExt;
import gov.nist.javax.sip.clientauthutils.DigestServerAuthenticationHelper;
import gov.nist.javax.sip.message.MessageExt;
import test.tck.msgflow.callflows.ProtocolObjects;
import test.tck.msgflow.callflows.TestAssertion;
import test.unit.gov.nist.javax.sip.stack.proxy.Records.MessageRecord;

/**
 * This class is a UAS template. Shootist is the guy that shoots and shootme is
 * the guy that gets shot.
 */
public class Shootme implements SipListenerExt {

    private static final Logger logger = LogManager.getLogger(Shootme.class);
    private static final String myAddress = "127.0.0.1";

    private final int port;
    private final String transport;

    private final AddressFactory addressFactory;
    private final HeaderFactory headerFactory;
    private final MessageFactory messageFactory;
    private final SipStack sipStack;
    private SipProvider sipProvider;

    private final Timer timer = new Timer();

    public boolean sendSessionProgress = true;
    public boolean sendReliableProvisional;
    /** 183 that long after the INVITE. */
    public long progressDelay = 0;
    /** Final response that long after the 183, after the PRACK when it is reliable. */
    public long okDelay = 300;
    /** Final response to the INVITE, 0 = never answer. */
    public int inviteResponse = Response.OK;
    /** Contact port of a 3xx final response. */
    public int redirectPort;
    /** -1 = never. BYE after the ACK. */
    public long byeDelay = -1;

    private volatile String toTag;
    private volatile ServerTransaction inviteStx;
    private volatile Request inviteRequest;
    private volatile boolean inviteAnswered;
    private volatile Dialog dialog;
    /** the last REGISTER sent */
    private volatile Request register;

    private final List<MessageRecord> receivedRequests = Collections.synchronizedList(new ArrayList<MessageRecord>());
    private final List<MessageRecord> receivedResponses = Collections
            .synchronizedList(new ArrayList<MessageRecord>());
    private final List<MessageRecord> sentRequests = Collections.synchronizedList(new ArrayList<MessageRecord>());
    private final List<DialogTimeoutEvent.Reason> dialogTimeoutReasons = Collections
            .synchronizedList(new ArrayList<DialogTimeoutEvent.Reason>());

    private volatile int acksSeen;
    private volatile boolean byeSeen;
    private volatile boolean byeOkSeen;
    private volatile boolean ioExceptionSeen;
    private volatile int timeoutEvents;

    public Shootme(int port, String transport) {
        this(port, transport, null);
    }

    public Shootme(int port, String transport, Properties properties) {
        this.port = port;
        this.transport = transport;
        ProtocolObjects protocolObjects = new ProtocolObjects("shootme-" + port, "gov.nist", transport, true, false,
                false, properties);
        this.addressFactory = protocolObjects.addressFactory;
        this.headerFactory = protocolObjects.headerFactory;
        this.messageFactory = protocolObjects.messageFactory;
        this.sipStack = protocolObjects.sipStack;
        try {
            ListeningPoint listeningPoint = sipStack.createListeningPoint(myAddress, port, transport);
            this.sipProvider = sipStack.createSipProvider(listeningPoint);
            this.sipProvider.addSipListener(this);
        } catch (Exception ex) {
            throw new RuntimeException("could not create shootme", ex);
        }
    }

    /**
     * REGISTER for the registrar's domain with a Route to the registrar, sent to the outbound
     * proxy by OutboundProxyRouter; a 401 gets it again with credentials
     */
    public void sendRegister(int registrarPort) {
        try {
            SipURI registrar = addressFactory.createSipURI(null, Shootist.REGISTRAR_REALM);
            SipURI aor = addressFactory.createSipURI("callee", Shootist.DOMAIN);
            FromHeader from = headerFactory.createFromHeader(addressFactory.createAddress(aor),
                    Integer.toHexString(new Random().nextInt(Integer.MAX_VALUE)));
            ToHeader to = headerFactory.createToHeader(addressFactory.createAddress(aor), null);
            List<ViaHeader> viaHeaders = new ArrayList<ViaHeader>();
            viaHeaders.add(headerFactory.createViaHeader(myAddress, port, transport, null));
            CallIdHeader callId = sipProvider.getNewCallId();
            Request register = messageFactory.createRequest(registrar, Request.REGISTER, callId,
                    headerFactory.createCSeqHeader(1L, Request.REGISTER), from, to, viaHeaders,
                    headerFactory.createMaxForwardsHeader(70));
            SipURI routeUri = addressFactory.createSipURI(null, myAddress);
            routeUri.setPort(registrarPort);
            routeUri.setTransportParam(transport);
            routeUri.setLrParam();
            register.addHeader(headerFactory.createRouteHeader(addressFactory.createAddress(routeUri)));
            register.addHeader(createContact());
            register.addHeader(headerFactory.createExpiresHeader(3600));
            this.register = register;
            ClientTransaction ct = sipProvider.getNewClientTransaction(register);
            logger.info("shootme:" + port + " sending REGISTER");
            ct.sendRequest();
        } catch (Exception ex) {
            throw new RuntimeException("could not send REGISTER", ex);
        }
    }

    /** the REGISTER again, CSeq up, with credentials for the 401 */
    private void sendRegister(WWWAuthenticateHeader challenge) throws Exception {
        Request retry = (Request) register.clone();
        CSeqHeader cseq = (CSeqHeader) retry.getHeader(CSeqHeader.NAME);
        cseq.setSeqNumber(cseq.getSeqNumber() + 1);
        retry.removeHeader(ViaHeader.NAME);
        retry.addHeader(headerFactory.createViaHeader(myAddress, port, transport, null));
        URI uri = retry.getRequestURI();
        MessageDigest md5 = MessageDigest.getInstance("MD5");
        String ha1 = DigestServerAuthenticationHelper
                .toHexString(md5.digest(("callee:" + challenge.getRealm() + ":" + Shootist.PASSWORD).getBytes()));
        String ha2 = DigestServerAuthenticationHelper
                .toHexString(md5.digest((Request.REGISTER + ":" + uri.toString()).getBytes()));
        AuthorizationHeader credentials = headerFactory.createAuthorizationHeader("Digest");
        credentials.setUsername("callee");
        credentials.setRealm(challenge.getRealm());
        credentials.setNonce(challenge.getNonce());
        credentials.setURI(uri);
        credentials.setAlgorithm("MD5");
        credentials.setResponse(DigestServerAuthenticationHelper
                .toHexString(md5.digest((ha1 + ":" + challenge.getNonce() + ":" + ha2).getBytes())));
        retry.addHeader(credentials);
        register = retry;
        ClientTransaction ct = sipProvider.getNewClientTransaction(retry);
        logger.info("shootme:" + port + " sending REGISTER with credentials");
        ct.sendRequest();
    }

    public void processRequest(RequestEvent requestEvent) {
        Request request = requestEvent.getRequest();
        String method = request.getMethod();
        MessageRecord record = Records.record(request);
        receivedRequests.add(record);
        logger.info("shootme:" + port + " received " + record);
        try {
            if (method.equals(Request.ACK)) {
                if (++acksSeen == 1) {
                    scheduleBye();
                }
                return;
            }
            ServerTransaction st = requestEvent.getServerTransaction();
            if (st == null) {
                st = ((SipProvider) requestEvent.getSource()).getNewServerTransaction(request);
            }
            if (method.equals(Request.INVITE)) {
                st.sendResponse(messageFactory.createResponse(Response.TRYING, request));
            }
            boolean initial = ((ToHeader) request.getHeader(ToHeader.NAME)).getTag() == null;
            if (method.equals(Request.INVITE) && initial) {
                processInitialInvite(request, st);
            } else if (method.equals(Request.PRACK)) {
                st.sendResponse(messageFactory.createResponse(Response.OK, request));
                scheduleInviteFinal();
            } else if (method.equals(Request.UPDATE)) {
                Response ok = messageFactory.createResponse(Response.OK, request);
                ok.addHeader(createContact());
                st.sendResponse(ok);
            } else if (method.equals(Request.BYE)) {
                byeSeen = true;
                st.sendResponse(messageFactory.createResponse(Response.OK, request));
            } else if (method.equals(Request.CANCEL)) {
                st.sendResponse(messageFactory.createResponse(Response.OK, request));
                sendInviteFinal(Response.REQUEST_TERMINATED);
            } else {
                st.sendResponse(messageFactory.createResponse(Response.METHOD_NOT_ALLOWED, request));
            }
        } catch (Exception ex) {
            logger.error("shootme: unexpected exception processing " + method, ex);
        }
    }

    private void processInitialInvite(Request request, ServerTransaction st) throws Exception {
        inviteStx = st;
        inviteRequest = request;
        dialog = st.getDialog();
        toTag = Integer.toHexString(new Random().nextInt());
        if (!sendSessionProgress && !sendReliableProvisional) {
            scheduleInviteFinal();
            return;
        }
        Runnable progress = new Runnable() {
            @Override
            public void run() {
                sendSessionProgress();
            }
        };
        if (progressDelay > 0) {
            schedule(progress, progressDelay);
        } else {
            progress.run();
        }
    }

    private void sendSessionProgress() {
        try {
            Response progress = createInviteResponse(Response.SESSION_PROGRESS);
            if (sendReliableProvisional) {
                progress.addHeader(headerFactory.createRequireHeader("100rel"));
                logger.info("shootme:" + port + " sending reliable 183");
                dialog.sendReliableProvisionalResponse(progress);
                return;
            }
            inviteStx.sendResponse(progress);
            scheduleInviteFinal();
        } catch (Exception ex) {
            logger.error("shootme: could not send 183", ex);
        }
    }

    private void scheduleInviteFinal() {
        if (inviteResponse == 0) {
            return;
        }
        schedule(new Runnable() {
            @Override
            public void run() {
                sendInviteFinal(inviteResponse);
            }
        }, okDelay);
    }

    private synchronized void sendInviteFinal(int status) {
        if (inviteStx == null || inviteAnswered) {
            return;
        }
        inviteAnswered = true;
        try {
            logger.info("shootme:" + port + " sending " + status + " to INVITE");
            inviteStx.sendResponse(createInviteResponse(status));
        } catch (Exception ex) {
            logger.error("shootme: could not answer INVITE", ex);
        }
    }

    private Response createInviteResponse(int status) throws Exception {
        Response response = messageFactory.createResponse(status, inviteRequest);
        ((ToHeader) response.getHeader(ToHeader.NAME)).setTag(toTag);
        if (status < 300) {
            response.addHeader(createContact());
        } else if (status < 400) {
            SipURI contactUri = addressFactory.createSipURI("callee", myAddress);
            contactUri.setPort(redirectPort);
            contactUri.setTransportParam(transport);
            response.addHeader(headerFactory.createContactHeader(addressFactory.createAddress(contactUri)));
        }
        return response;
    }

    private void scheduleBye() {
        if (byeDelay < 0) {
            return;
        }
        schedule(new Runnable() {
            @Override
            public void run() {
                sendBye();
            }
        }, byeDelay);
    }

    public void sendBye() {
        try {
            ClientTransaction ct = sipProvider.getNewClientTransaction(dialog.createRequest(Request.BYE));
            logger.info("shootme:" + port + " sending BYE");
            dialog.sendRequest(ct);
        } catch (Exception ex) {
            logger.error("shootme: could not send BYE", ex);
        }
    }

    public void processResponse(ResponseEvent responseEvent) {
        Response response = responseEvent.getResponse();
        boolean retransmission = responseEvent instanceof ResponseEventExt
                && ((ResponseEventExt) responseEvent).isRetransmission();
        MessageRecord record = Records.record(response, retransmission);
        receivedResponses.add(record);
        logger.info("shootme:" + port + " received " + record);
        try {
            if (Request.BYE.equals(record.method) && record.status == Response.OK) {
                byeOkSeen = true;
            } else if (Request.REGISTER.equals(record.method) && record.status == Response.UNAUTHORIZED
                    && !retransmission) {
                sendRegister((WWWAuthenticateHeader) response.getHeader(WWWAuthenticateHeader.NAME));
            }
        } catch (Exception ex) {
            logger.error("shootme: unexpected exception processing response " + record.status, ex);
        }
    }

    public void processMessageSent(MessageExt messageSentEvent, TransactionExt transaction) {
        if (messageSentEvent instanceof Request) {
            MessageRecord record = Records.record(messageSentEvent);
            sentRequests.add(record);
            logger.info("shootme:" + port + " sent " + record);
        }
    }

    public void processDialogTimeout(DialogTimeoutEvent timeoutEvent) {
        logger.info("shootme:" + port + " dialog timeout " + timeoutEvent.getReason());
        dialogTimeoutReasons.add(timeoutEvent.getReason());
    }

    public void processTimeout(TimeoutEvent e) {
        timeoutEvents++;
        logger.info("timeout event:" + e);
    }

    public void processIOException(IOExceptionEvent e) {
        ioExceptionSeen = true;
        logger.error("shootme: IOException:" + e);
    }

    public void processTransactionTerminated(TransactionTerminatedEvent e) {
        logger.info("Transaction terminated event recieved:" + e);
    }

    public void processDialogTerminated(DialogTerminatedEvent e) {
        logger.info("dialog terminated event recieved:" + e);
    }

    public boolean isIoExceptionSeen() {
        return ioExceptionSeen;
    }

    public int getTimeoutEvents() {
        return timeoutEvents;
    }

    public List<DialogTimeoutEvent.Reason> getDialogTimeoutReasons() {
        return dialogTimeoutReasons;
    }

    public List<MessageRecord> getReceivedRequests() {
        return receivedRequests;
    }

    public List<MessageRecord> getReceivedResponses() {
        return receivedResponses;
    }

    public List<MessageRecord> getSentRequests() {
        return sentRequests;
    }

    /** the INVITE that opened the dialog, as it came in */
    public MessageRecord getFirstReceivedRequest() {
        synchronized (receivedRequests) {
            return receivedRequests.isEmpty() ? null : receivedRequests.get(0);
        }
    }

    public String getToTag() {
        return toTag;
    }

    public int getPort() {
        return port;
    }

    public TestAssertion getByeAssertion() {
        return new TestAssertion() {
            @Override
            public boolean assertCondition() {
                return byeSeen;
            }
        };
    }

    public TestAssertion getByeOkAssertion() {
        return new TestAssertion() {
            @Override
            public boolean assertCondition() {
                return byeOkSeen;
            }
        };
    }

    public TestAssertion getReceivedRequestsAssertion(final String method, final int count) {
        return new TestAssertion() {
            @Override
            public boolean assertCondition() {
                return Records.requests(receivedRequests, method).size() == count;
            }
        };
    }

    public TestAssertion getResponseAssertion(final int status, final String method) {
        return new TestAssertion() {
            @Override
            public boolean assertCondition() {
                return !Records.responses(receivedResponses, status, method).isEmpty();
            }
        };
    }

    private void schedule(final Runnable task, long delay) {
        timer.schedule(new TimerTask() {
            @Override
            public void run() {
                try {
                    task.run();
                } catch (Throwable t) {
                    logger.error("shootme: scheduled task failed", t);
                }
            }
        }, delay);
    }

    private ContactHeader createContact() throws Exception {
        SipURI contactUri = addressFactory.createSipURI("callee", myAddress);
        contactUri.setPort(port);
        contactUri.setTransportParam(transport);
        Address contactAddress = addressFactory.createAddress(contactUri);
        return headerFactory.createContactHeader(contactAddress);
    }

    public void stop() {
        timer.cancel();
        sipStack.stop();
    }

    public int getClientTransactionTableSize() {
        return ((SipStackImpl) sipStack).getClientTransactionTableSize();
    }

    public int getServerTransactionTableSize() {
        return ((SipStackImpl) sipStack).getServerTransactionTableSize();
    }

    public int getDialogCount() {
        return ((SipStackImpl) sipStack).getDialogs().size();
    }

    public TestAssertion getNoTransactionsAssertion() {
        return new TestAssertion() {
            @Override
            public boolean assertCondition() {
                return getClientTransactionTableSize() == 0 && getServerTransactionTableSize() == 0;
            }
        };
    }

    public TestAssertion getNoDialogsAssertion() {
        return new TestAssertion() {
            @Override
            public boolean assertCondition() {
                return getDialogCount() == 0;
            }
        };
    }
}
