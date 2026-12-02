package test.unit.gov.nist.javax.sip.stack.proxy;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.ListIterator;
import java.util.Properties;
import java.util.Random;
import java.util.Set;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.ConcurrentHashMap;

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
import javax.sip.header.ExpiresHeader;
import javax.sip.header.FromHeader;
import javax.sip.header.HeaderFactory;
import javax.sip.header.MaxForwardsHeader;
import javax.sip.header.ProxyAuthenticateHeader;
import javax.sip.header.ProxyAuthorizationHeader;
import javax.sip.header.RSeqHeader;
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
import gov.nist.javax.sip.header.ims.PathHeader;
import gov.nist.javax.sip.message.MessageExt;
import test.tck.msgflow.callflows.ProtocolObjects;
import test.tck.msgflow.callflows.TestAssertion;
import test.unit.gov.nist.javax.sip.stack.proxy.Records.MessageRecord;

/**
 * This class is a UAC template. Shootist is the guy that shoots and shootme is
 * the guy that gets shot.
 */
public class Shootist implements SipListenerExt {

    private static final Logger logger = LogManager.getLogger(Shootist.class);
    private static final String myAddress = "127.0.0.1";

    static final String DOMAIN = "proxy.test";
    static final String USERNAME = "caller";
    static final String PASSWORD = "secret";
    static final String REGISTRAR_REALM = "registrar.test";

    private final int port;
    private final int proxyPort;
    private final String transport;

    private final AddressFactory addressFactory;
    private final HeaderFactory headerFactory;
    private final MessageFactory messageFactory;
    private final SipStack sipStack;
    private SipProvider sipProvider;

    private final Timer timer = new Timer();

    /** Early UPDATE once the 183 arrives. */
    public boolean sendUpdate;
    /** CANCEL once the 183 arrives. */
    public boolean cancelOnProvisional;
    /** -1 = never. BYE after the ACK. */
    public long byeDelay = -1;
    /** -1 = never. BYE on a second answered fork, after its ACK. */
    public long forkedByeDelay = -1;
    /** Answer a 407 to the INVITE with a REGISTER, then call again with credentials. */
    public boolean registerOnChallenge;

    private volatile URI inviteTarget;
    private volatile ProxyAuthenticateHeader challenge;
    private volatile Dialog dialog;
    private volatile String answeredTag;
    private volatile ClientTransaction inviteTransaction;
    private final Set<String> inviteOksHandled = ConcurrentHashMap.newKeySet();
    private volatile boolean updateSent;
    private volatile boolean cancelSent;
    private volatile boolean registerSent;
    /** registrar role: the binding of the last REGISTER */
    private volatile URI bindingContact;
    private volatile List<Address> bindingPath = new ArrayList<Address>();

    private final List<MessageRecord> sentRequests = Collections.synchronizedList(new ArrayList<MessageRecord>());
    private final List<MessageRecord> receivedResponses = Collections
            .synchronizedList(new ArrayList<MessageRecord>());
    private final List<MessageRecord> receivedRequests = Collections.synchronizedList(new ArrayList<MessageRecord>());
    private final List<DialogTimeoutEvent.Reason> dialogTimeoutReasons = Collections
            .synchronizedList(new ArrayList<DialogTimeoutEvent.Reason>());

    private volatile boolean inviteOkSeen;
    private volatile int forkedOksSeen;
    private volatile boolean byeOkSeen;
    private volatile boolean byeReceived;
    private volatile boolean registerReceived;
    private volatile boolean ioExceptionSeen;
    private volatile int timeoutEvents;

    public Shootist(int port, int proxyPort, String transport, Properties properties) {
        this.port = port;
        this.proxyPort = proxyPort;
        this.transport = transport;
        ProtocolObjects protocolObjects = new ProtocolObjects("shootist-" + port, "gov.nist", transport, true, false,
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
            throw new RuntimeException("could not create shootist", ex);
        }
    }

    /** INVITE to the UAS, with a Route to the proxy */
    public void sendInvite(int targetPort, String targetTransport) {
        try {
            SipURI target = addressFactory.createSipURI("callee", myAddress);
            target.setPort(targetPort);
            target.setTransportParam(targetTransport);
            sendInvite(target, Collections.singletonList(proxyRoute()), null);
        } catch (Exception ex) {
            throw new RuntimeException("could not send INVITE", ex);
        }
    }

    /** registrar role: INVITE to the registered Contact, routed by the Path of its REGISTER */
    public void sendInviteToBinding() {
        try {
            sendInvite(bindingContact, bindingPath, null);
        } catch (Exception ex) {
            throw new RuntimeException("could not send INVITE", ex);
        }
    }

    private void sendInvite(URI target, List<Address> routes, ProxyAuthenticateHeader challenge) throws Exception {
        inviteTarget = target;
        Request invite = createRequest(Request.INVITE, target, "callee", routes);
        invite.addHeader(headerFactory.createSupportedHeader("100rel"));
        if (challenge != null) {
            invite.addHeader(createCredentials(Request.INVITE, target, challenge));
        }
        inviteTransaction = sipProvider.getNewClientTransaction(invite);
        logger.info("shootist:" + port + " sending INVITE to " + target);
        inviteTransaction.sendRequest();
    }

    private void sendRegister(ProxyAuthenticateHeader challenge) throws Exception {
        SipURI registrar = addressFactory.createSipURI(null, myAddress);
        registrar.setPort(proxyPort);
        registrar.setTransportParam(transport);
        Request register = createRequest(Request.REGISTER, registrar, USERNAME,
                Collections.singletonList(proxyRoute()));
        register.addHeader(headerFactory.createExpiresHeader(3600));
        register.addHeader(createCredentials(Request.REGISTER, registrar, challenge));
        ClientTransaction ct = sipProvider.getNewClientTransaction(register);
        logger.info("shootist:" + port + " sending REGISTER answering the challenge");
        ct.sendRequest();
    }

    /** digest without qop */
    private ProxyAuthorizationHeader createCredentials(String method, URI uri, ProxyAuthenticateHeader challenge)
            throws Exception {
        MessageDigest md5 = MessageDigest.getInstance("MD5");
        String ha1 = DigestServerAuthenticationHelper
                .toHexString(md5.digest((USERNAME + ":" + challenge.getRealm() + ":" + PASSWORD).getBytes()));
        String ha2 = DigestServerAuthenticationHelper
                .toHexString(md5.digest((method + ":" + uri.toString()).getBytes()));
        String response = DigestServerAuthenticationHelper
                .toHexString(md5.digest((ha1 + ":" + challenge.getNonce() + ":" + ha2).getBytes()));
        ProxyAuthorizationHeader credentials = headerFactory.createProxyAuthorizationHeader("Digest");
        credentials.setUsername(USERNAME);
        credentials.setRealm(challenge.getRealm());
        credentials.setNonce(challenge.getNonce());
        credentials.setURI(uri);
        credentials.setAlgorithm("MD5");
        credentials.setResponse(response);
        return credentials;
    }

    private Request createRequest(String method, URI requestUri, String toUser, List<Address> routes)
            throws Exception {
        SipURI fromUri = addressFactory.createSipURI(USERNAME, DOMAIN);
        String fromTag = Integer.toHexString(new Random().nextInt(Integer.MAX_VALUE));
        FromHeader fromHeader = headerFactory.createFromHeader(addressFactory.createAddress(fromUri), fromTag);
        SipURI toUri = addressFactory.createSipURI(toUser, DOMAIN);
        ToHeader toHeader = headerFactory.createToHeader(addressFactory.createAddress(toUri), null);

        List<ViaHeader> viaHeaders = new ArrayList<ViaHeader>();
        viaHeaders.add(headerFactory.createViaHeader(myAddress, port, transport, null));
        CallIdHeader callIdHeader = sipProvider.getNewCallId();
        CSeqHeader cSeqHeader = headerFactory.createCSeqHeader(1L, method);
        MaxForwardsHeader maxForwards = headerFactory.createMaxForwardsHeader(70);

        Request request = messageFactory.createRequest(requestUri, method, callIdHeader, cSeqHeader, fromHeader,
                toHeader, viaHeaders, maxForwards);
        for (Address route : routes) {
            request.addHeader(headerFactory.createRouteHeader((Address) route.clone()));
        }
        request.addHeader(createContact());
        return request;
    }

    private Address proxyRoute() throws Exception {
        SipURI routeUri = addressFactory.createSipURI(null, myAddress);
        routeUri.setPort(proxyPort);
        routeUri.setTransportParam(transport);
        routeUri.setLrParam();
        return addressFactory.createAddress(routeUri);
    }

    private void sendInDialog(Dialog d, Request request) throws Exception {
        ClientTransaction ct = sipProvider.getNewClientTransaction(request);
        logger.info("shootist:" + port + " sending " + request.getMethod());
        d.sendRequest(ct);
    }

    private void sendEarlyUpdate(Dialog earlyDialog) {
        try {
            Request update = earlyDialog.createRequest(Request.UPDATE);
            update.setHeader(createContact());
            sendInDialog(earlyDialog, update);
        } catch (Exception ex) {
            logger.error("shootist: could not send early UPDATE", ex);
        }
    }

    private void sendBye(Dialog d) {
        try {
            sendInDialog(d, d.createRequest(Request.BYE));
        } catch (Exception ex) {
            logger.error("shootist: could not send BYE", ex);
        }
    }

    private void schedule(final Runnable task, long delay) {
        timer.schedule(new TimerTask() {
            @Override
            public void run() {
                try {
                    task.run();
                } catch (Throwable t) {
                    logger.error("shootist: scheduled task failed", t);
                }
            }
        }, delay);
    }

    public synchronized void processResponse(ResponseEvent responseEvent) {
        Response response = responseEvent.getResponse();
        boolean retransmission = responseEvent instanceof ResponseEventExt
                && ((ResponseEventExt) responseEvent).isRetransmission();
        MessageRecord record = Records.record(response, retransmission);
        receivedResponses.add(record);
        int status = response.getStatusCode();
        String method = record.method;
        logger.info("shootist:" + port + " received " + record);
        try {
            if (status == Response.TRYING) {
                return;
            }
            if (Request.INVITE.equals(method)) {
                if (status / 100 == 1) {
                    if (response.getHeader(RSeqHeader.NAME) != null && !retransmission) {
                        Dialog early = responseEvent.getDialog();
                        sendInDialog(early, early.createPrack(response));
                    }
                    if (cancelOnProvisional && !cancelSent) {
                        cancelSent = true;
                        Request cancel = inviteTransaction.createCancel();
                        sipProvider.getNewClientTransaction(cancel).sendRequest();
                    }
                    if (sendUpdate && !updateSent && record.toTag != null) {
                        updateSent = true;
                        sendEarlyUpdate(responseEvent.getDialog());
                    }
                } else if (status / 100 == 2) {
                    processInviteOk(responseEvent, record);
                } else if (status == Response.PROXY_AUTHENTICATION_REQUIRED && registerOnChallenge && !registerSent) {
                    registerSent = true;
                    challenge = (ProxyAuthenticateHeader) response.getHeader(ProxyAuthenticateHeader.NAME);
                    sendRegister(challenge);
                }
            } else if (Request.REGISTER.equals(method)) {
                if (status / 100 == 2 && registerOnChallenge && !retransmission) {
                    // registered, call again with credentials for the same challenge
                    sendInvite(inviteTarget, Collections.singletonList(proxyRoute()), challenge);
                }
            } else if (Request.BYE.equals(method) && status == Response.OK) {
                byeOkSeen = true;
            }
        } catch (Exception ex) {
            logger.error("shootist: unexpected exception processing response " + status, ex);
        }
    }

    private void processInviteOk(ResponseEvent responseEvent, MessageRecord record) throws Exception {
        final Dialog okDialog = responseEvent.getDialog();
        if (!inviteOksHandled.add(record.cseq + ":" + record.toTag)) {
            logger.info("shootist:" + port + " retransmitted 200 for INVITE cseq=" + record.cseq + ", ignoring");
            return;
        }
        okDialog.sendAck(okDialog.createAck(record.cseq));
        if (inviteOkSeen) {
            // another fork answered too
            forkedOksSeen++;
            if (forkedByeDelay >= 0) {
                schedule(new Runnable() {
                    @Override
                    public void run() {
                        sendBye(okDialog);
                    }
                }, forkedByeDelay);
            }
            return;
        }
        inviteOkSeen = true;
        answeredTag = record.toTag;
        dialog = okDialog;
        if (byeDelay >= 0) {
            schedule(new Runnable() {
                @Override
                public void run() {
                    sendBye(dialog);
                }
            }, byeDelay);
        }
    }

    public void processRequest(RequestEvent requestEvent) {
        Request request = requestEvent.getRequest();
        String method = request.getMethod();
        MessageRecord record = Records.record(request);
        receivedRequests.add(record);
        logger.info("shootist:" + port + " received " + record);
        try {
            if (method.equals(Request.ACK)) {
                return;
            }
            ServerTransaction st = requestEvent.getServerTransaction();
            if (st == null) {
                st = ((SipProvider) requestEvent.getSource()).getNewServerTransaction(request);
            }
            if (method.equals(Request.BYE)) {
                byeReceived = true;
                st.sendResponse(messageFactory.createResponse(Response.OK, request));
            } else if (method.equals(Request.REGISTER)) {
                processRegister(st, request);
            } else {
                st.sendResponse(messageFactory.createResponse(Response.METHOD_NOT_ALLOWED, request));
            }
        } catch (Exception ex) {
            logger.error("shootist: unexpected exception processing " + method, ex);
        }
    }

    /** registrar role: keep Contact and Path, 200 */
    private void processRegister(ServerTransaction st, Request request) throws Exception {
        if (request.getHeader(AuthorizationHeader.NAME) == null) {
            // credentials are not checked, the proxy only has to carry them
            Response unauthorized = messageFactory.createResponse(Response.UNAUTHORIZED, request);
            ((ToHeader) unauthorized.getHeader(ToHeader.NAME)).setTag(Integer.toHexString(new Random().nextInt()));
            WWWAuthenticateHeader challenge = headerFactory.createWWWAuthenticateHeader("Digest");
            challenge.setRealm(REGISTRAR_REALM);
            challenge.setNonce(Integer.toHexString(new Random().nextInt()));
            unauthorized.addHeader(challenge);
            logger.info("shootist:" + port + " challenging REGISTER");
            st.sendResponse(unauthorized);
            return;
        }
        bindingContact =(URI) ((ContactHeader) request.getHeader(ContactHeader.NAME)).getAddress().getURI().clone();
        List<Address> path = new ArrayList<Address>();
        ListIterator<?> it = request.getHeaders(PathHeader.NAME);
        while (it != null && it.hasNext()) {
            path.add((Address) ((PathHeader) it.next()).getAddress().clone());
        }
        bindingPath = path;
        Response ok = messageFactory.createResponse(Response.OK, request);
        ((ToHeader) ok.getHeader(ToHeader.NAME)).setTag(Integer.toHexString(new Random().nextInt()));
        ok.addHeader((ContactHeader) request.getHeader(ContactHeader.NAME).clone());
        ExpiresHeader expires = (ExpiresHeader) request.getHeader(ExpiresHeader.NAME);
        if (expires != null) {
            ok.addHeader((ExpiresHeader) expires.clone());
        }
        logger.info("shootist:" + port + " registered " + bindingContact + " path " + bindingPath);
        st.sendResponse(ok);
        registerReceived = true;
    }

    public void processMessageSent(MessageExt messageSentEvent, TransactionExt transaction) {
        if (messageSentEvent instanceof Request) {
            MessageRecord record = Records.record(messageSentEvent);
            sentRequests.add(record);
            logger.info("shootist:" + port + " sent " + record);
        }
    }

    public void processDialogTimeout(DialogTimeoutEvent timeoutEvent) {
        logger.info("shootist:" + port + " dialog timeout " + timeoutEvent.getReason());
        dialogTimeoutReasons.add(timeoutEvent.getReason());
        if (timeoutEvent.getReason() == DialogTimeoutEvent.Reason.EarlyStateTimeout) {
            timeoutEvent.getDialog().delete();
        }
    }

    public void processTimeout(TimeoutEvent e) {
        timeoutEvents++;
        logger.info("timeout event:" + e);
    }

    public void processIOException(IOExceptionEvent e) {
        ioExceptionSeen = true;
        logger.error("shootist: IOException:" + e);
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

    public int getForkedOksSeen() {
        return forkedOksSeen;
    }

    public String getAnsweredTag() {
        return answeredTag;
    }

    /** the 407 the INVITE got, null when none */
    public ProxyAuthenticateHeader getChallenge() {
        return challenge;
    }

    public List<DialogTimeoutEvent.Reason> getDialogTimeoutReasons() {
        return dialogTimeoutReasons;
    }

    public List<MessageRecord> getReceivedResponses() {
        return receivedResponses;
    }

    public List<MessageRecord> getReceivedRequests() {
        return receivedRequests;
    }

    public List<MessageRecord> getSentRequests() {
        return sentRequests;
    }

    public List<MessageRecord> getSentRequests(String method) {
        return Records.requests(sentRequests, method);
    }

    public List<MessageRecord> getResponses(int status, String method) {
        return Records.responses(receivedResponses, status, method);
    }

    public TestAssertion getInviteOkAssertion() {
        return new TestAssertion() {
            @Override
            public boolean assertCondition() {
                return inviteOkSeen;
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

    public TestAssertion getByeReceivedAssertion() {
        return new TestAssertion() {
            @Override
            public boolean assertCondition() {
                return byeReceived;
            }
        };
    }

    public TestAssertion getRegisterReceivedAssertion() {
        return new TestAssertion() {
            @Override
            public boolean assertCondition() {
                return registerReceived;
            }
        };
    }

    public TestAssertion getResponseAssertion(final int status, final String method) {
        return new TestAssertion() {
            @Override
            public boolean assertCondition() {
                return !getResponses(status, method).isEmpty();
            }
        };
    }

    private ContactHeader createContact() throws Exception {
        SipURI contactUri = addressFactory.createSipURI(USERNAME, myAddress);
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
