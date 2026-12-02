package test.unit.gov.nist.javax.sip.stack.proxy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import java.util.Set;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.sip.ClientTransaction;
import javax.sip.DialogTerminatedEvent;
import javax.sip.IOExceptionEvent;
import javax.sip.ListeningPoint;
import javax.sip.RequestEvent;
import javax.sip.ResponseEvent;
import javax.sip.ServerTransaction;
import javax.sip.SipProvider;
import javax.sip.SipStack;
import javax.sip.TimeoutEvent;
import javax.sip.TransactionState;
import javax.sip.TransactionTerminatedEvent;
import javax.sip.address.Address;
import javax.sip.address.AddressFactory;
import javax.sip.address.SipURI;
import javax.sip.address.URI;
import javax.sip.header.ContactHeader;
import javax.sip.header.ExpiresHeader;
import javax.sip.header.FromHeader;
import javax.sip.header.Header;
import javax.sip.header.HeaderFactory;
import javax.sip.header.MaxForwardsHeader;
import javax.sip.header.ProxyAuthenticateHeader;
import javax.sip.header.ProxyAuthorizationHeader;
import javax.sip.header.RouteHeader;
import javax.sip.header.ToHeader;
import javax.sip.header.ViaHeader;
import javax.sip.message.Message;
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
import gov.nist.javax.sip.header.HeaderFactoryExt;
import gov.nist.javax.sip.message.MessageExt;
import test.tck.msgflow.callflows.ProtocolObjects;
import test.tck.msgflow.callflows.TestAssertion;
import test.unit.gov.nist.javax.sip.stack.proxy.Records.MessageRecord;

/**
 * A very simple record-routing proxy for one call on UDP and TCP;
 * stateful by default 
 */
public class Proxy implements SipListenerExt {

    private static final Logger logger = LogManager.getLogger(Proxy.class);
    private static final String myAddress = "127.0.0.1";
    private static final String BRANCH_MAGIC_COOKIE = "z9hG4bK";

    private final int port;
    private final List<SipURI> targets = new ArrayList<SipURI>();

    private final AddressFactory addressFactory;
    private final HeaderFactory headerFactory;
    private final MessageFactory messageFactory;
    private final SipStack sipStack;
    private SipProvider sipProvider;

    private final Timer timer = new Timer();

    /** Forward everything statelessly: no transactions, no 100, first target only. */
    public boolean stateless;
    /** Try the targets one after the other instead of all at once. */
    public boolean sequential;
    /** Leave the other branches alone when one answers 2xx. */
    public boolean noCancel;
    /** Recurse on the Contacts of a 3xx. */
    public boolean recurse = true;
    /** ms, 0 = never. Per branch: CANCEL it, then the next target, or 408 to the caller. */
    public long proxyTimeout;
    /** Digest realm, null = no authentication. INVITE without credentials from an unknown AOR gets 407. */
    public String realm;
    public String username;
    public String password;
    /** Path on forwarded REGISTERs. */
    public boolean addPath;

    // the one INVITE and its branches
    private ServerTransaction inviteStx;
    private Request inviteRequest;
    private final List<ClientTransaction> branches = new CopyOnWriteArrayList<ClientTransaction>();
    private final Set<ClientTransaction> finishedBranches = ConcurrentHashMap.newKeySet();
    private final Set<ClientTransaction> cancelledBranches = ConcurrentHashMap.newKeySet();
    /** cancelled on a timeout or a 2xx, what they answer stays here */
    private final Set<ClientTransaction> abandonedBranches = ConcurrentHashMap.newKeySet();
    /** cancelled before any provisional came in, CANCEL goes out with the first one */
    private final Set<ClientTransaction> pendingCancels = ConcurrentHashMap.newKeySet();
    private final Map<ClientTransaction, TimerTask> branchTimers = new ConcurrentHashMap<ClientTransaction, TimerTask>();
    private final LinkedList<SipURI> pendingTargets = new LinkedList<SipURI>();
    /** non-2xx finals of the branches not abandoned, to pick the best one from */
    private final List<Response> finalResponses = new ArrayList<Response>();
    private boolean answered;
    private boolean finalSent;
    private boolean cancelledByCaller;
    /** To tag of the responses the proxy makes itself */
    private final String tag = Integer.toHexString(new Random().nextInt());

    /** top Via branches of the INVITEs received, their ACKs are hop by hop */
    private final Set<String> inviteBranches = ConcurrentHashMap.newKeySet();
    private final Set<String> authenticated = ConcurrentHashMap.newKeySet();
    private volatile String nonce;
    private DigestServerAuthenticationHelper authenticationHelper;

    private final List<MessageRecord> receivedRequests = Collections.synchronizedList(new ArrayList<MessageRecord>());
    private final List<MessageRecord> receivedResponses = Collections
            .synchronizedList(new ArrayList<MessageRecord>());
    private final List<MessageRecord> sentRequests = Collections.synchronizedList(new ArrayList<MessageRecord>());
    private final List<MessageRecord> sentResponses = Collections.synchronizedList(new ArrayList<MessageRecord>());
    /** requests and responses in the order they went out */
    private final List<MessageRecord> sent = Collections.synchronizedList(new ArrayList<MessageRecord>());
    private final List<DialogTimeoutEvent.Reason> dialogTimeoutReasons = Collections
            .synchronizedList(new ArrayList<DialogTimeoutEvent.Reason>());
    private volatile int transactionsCreated;
    private volatile int proxyTimeouts;
    private volatile boolean ioExceptionSeen;
    private volatile int timeoutEvents;

    /** targets are sip:callee@127.0.0.1:port;transport=targetTransport */
    public Proxy(int port, String targetTransport, Properties properties, int... targetPorts) {
        this.port = port;
        ProtocolObjects protocolObjects = new ProtocolObjects("proxy-" + port, "gov.nist", ListeningPoint.UDP, false,
                false, false, properties);
        this.addressFactory = protocolObjects.addressFactory;
        this.headerFactory = protocolObjects.headerFactory;
        this.messageFactory = protocolObjects.messageFactory;
        this.sipStack = protocolObjects.sipStack;
        try {
            for (int targetPort : targetPorts) {
                SipURI target = addressFactory.createSipURI("callee", myAddress);
                target.setPort(targetPort);
                target.setTransportParam(targetTransport);
                targets.add(target);
            }
            this.authenticationHelper = new DigestServerAuthenticationHelper();
            this.sipProvider = sipStack
                    .createSipProvider(sipStack.createListeningPoint(myAddress, port, ListeningPoint.UDP));
            this.sipProvider.addListeningPoint(sipStack.createListeningPoint(myAddress, port, ListeningPoint.TCP));
            this.sipProvider.addSipListener(this);
        } catch (Exception ex) {
            throw new RuntimeException("could not create proxy", ex);
        }
    }

    public void processRequest(RequestEvent requestEvent) {
        Request request = requestEvent.getRequest();
        String method = request.getMethod();
        MessageRecord record = Records.record(request);
        receivedRequests.add(record);
        logger.info("proxy:" + port + " received " + record);
        try {
            if (stateless) {
                forwardStatelessly(request);
                return;
            }
            if (method.equals(Request.ACK)) {
                processAck(request);
                return;
            }
            ServerTransaction st = requestEvent.getServerTransaction();
            if (st == null) {
                st = sipProvider.getNewServerTransaction(request);
                transactionsCreated++;
            }
            boolean initial = ((ToHeader) request.getHeader(ToHeader.NAME)).getTag() == null;
            if (method.equals(Request.CANCEL)) {
                processCancel(st, request);
            } else if (initial && method.equals(Request.INVITE)) {
                processInitialInvite(st, request);
            } else if (initial && method.equals(Request.REGISTER) && realm != null) {
                processRegister(st, request);
            } else {
                forward(st, request);
            }
        } catch (Exception ex) {
            logger.error("proxy: unexpected exception processing " + method, ex);
        }
    }

    private synchronized void processInitialInvite(ServerTransaction st, Request request) throws Exception {
        st.sendResponse(messageFactory.createResponse(Response.TRYING, request));
        inviteBranches.add(topBranch(request));
        if (realm != null && !hasValidCredentials(request) && !authenticated.contains(fromUri(request))) {
            challenge(st, request);
            return;
        }
        inviteStx = st;
        inviteRequest = request;
        List<SipURI> targetSet = targets.isEmpty() ? Collections.singletonList((SipURI) request.getRequestURI())
                : targets;
        if (sequential) {
            pendingTargets.addAll(targetSet);
            startBranch(pendingTargets.removeFirst());
        } else {
            for (SipURI target : targetSet) {
                startBranch(target);
            }
        }
    }

    private void startBranch(SipURI target) throws Exception {
        Request out = createForwardedRequest(inviteRequest, target, null);
        ClientTransaction ct = sipProvider.getNewClientTransaction(out);
        transactionsCreated++;
        branches.add(ct);
        if (proxyTimeout > 0) {
            scheduleBranchTimeout(ct);
        }
        logger.info("proxy:" + port + " branching INVITE to " + target);
        ct.sendRequest();
    }

    /** non-INVITE requests, and requests inside a dialog: one client transaction each */
    private void forward(ServerTransaction st, Request request) throws Exception {
        Request out = createForwardedRequest(request, null, null);
        ClientTransaction ct = sipProvider.getNewClientTransaction(out);
        transactionsCreated++;
        ct.setApplicationData(st);
        logger.info("proxy:" + port + " forwarding " + request.getMethod());
        ct.sendRequest();
    }

    private void processAck(Request request) throws Exception {
        if (inviteBranches.contains(topBranch(request))) {
            // ACK to a non-2xx, it ends at this hop
            return;
        }
        // ACK to a 2xx is forwarded statelessly
        sipProvider.sendRequest(createForwardedRequest(request, null, statelessBranch(request)));
    }

    /** 200 to the CANCEL, CANCEL on every branch; the caller gets the best final once they are all done */
    private synchronized void processCancel(ServerTransaction st, Request request) throws Exception {
        st.sendResponse(messageFactory.createResponse(Response.OK, request));
        cancelledByCaller = true;
        pendingTargets.clear();
        cancelPendingBranches(false);
    }

    private void processRegister(ServerTransaction st, Request request) throws Exception {
        if (!hasValidCredentials(request)) {
            challenge(st, request);
            return;
        }
        authenticated.add(fromUri(request));
        logger.info("proxy:" + port + " authenticated " + fromUri(request));
        Response ok = createLocalResponse(Response.OK, request);
        copyHeader(request, ok, ContactHeader.NAME);
        copyHeader(request, ok, ExpiresHeader.NAME);
        st.sendResponse(ok);
    }

    /** credentials for our realm, answering the nonce we sent */
    private boolean hasValidCredentials(Request request) {
        ProxyAuthorizationHeader credentials = ownCredentials(request);
        return credentials != null && nonce != null && nonce.equals(credentials.getNonce())
                && username.equals(credentials.getUsername())
                && authenticationHelper.doAuthenticatePlainTextPassword(request, password);
    }

    private ProxyAuthorizationHeader ownCredentials(Request request) {
        ListIterator<?> it = request.getHeaders(ProxyAuthorizationHeader.NAME);
        while (it != null && it.hasNext()) {
            ProxyAuthorizationHeader credentials = (ProxyAuthorizationHeader) it.next();
            if (realm.equals(credentials.getRealm())) {
                return credentials;
            }
        }
        return null;
    }

    private void challenge(ServerTransaction st, Request request) throws Exception {
        Response challenge = createLocalResponse(Response.PROXY_AUTHENTICATION_REQUIRED, request);
        authenticationHelper.generateChallenge(headerFactory, challenge, realm);
        nonce = ((ProxyAuthenticateHeader) challenge.getHeader(ProxyAuthenticateHeader.NAME)).getNonce();
        logger.info("proxy:" + port + " challenging " + request.getMethod());
        st.sendResponse(challenge);
    }

    /** no transactions, the branch follows from the incoming one */
    private void forwardStatelessly(Request request) throws Exception {
        boolean initial = ((ToHeader) request.getHeader(ToHeader.NAME)).getTag() == null;
        SipURI target = initial && request.getMethod().equals(Request.INVITE) && !targets.isEmpty() ? targets.get(0)
                : null;
        logger.info("proxy:" + port + " forwarding " + request.getMethod() + " statelessly");
        sipProvider.sendRequest(createForwardedRequest(request, target, statelessBranch(request)));
    }

    /**
     * own Routes out, the target as Request-URI, Max-Forwards down, our credentials out,
     * Record-Route on the initial INVITE and Path on REGISTER (twice when the transport
     * changes), own Via on top
     */
    private Request createForwardedRequest(Request request, SipURI target, String branch) throws Exception {
        Request out = (Request) request.clone();
        String inTransport = ((ViaHeader) request.getHeader(ViaHeader.NAME)).getTransport();
        RouteHeader topRoute = (RouteHeader) out.getHeader(RouteHeader.NAME);
        while (topRoute != null && isMe(topRoute.getAddress())) {
            out.removeFirst(RouteHeader.NAME);
            topRoute = (RouteHeader) out.getHeader(RouteHeader.NAME);
        }
        if (target != null) {
            out.setRequestURI((URI) target.clone());
        }
        ((MaxForwardsHeader) out.getHeader(MaxForwardsHeader.NAME)).decrementMaxForwards();
        if (realm != null) {
            removeOwnCredentials(out);
        }
        String outTransport = nextHopTransport(out);
        boolean initial = ((ToHeader) out.getHeader(ToHeader.NAME)).getTag() == null;
        if (initial && out.getMethod().equals(Request.INVITE)) {
            if (!outTransport.equalsIgnoreCase(inTransport)) {
                out.addFirst(headerFactory.createRecordRouteHeader(createAddress(inTransport)));
            }
            out.addFirst(headerFactory.createRecordRouteHeader(createAddress(outTransport)));
        }
        if (addPath && out.getMethod().equals(Request.REGISTER)) {
            HeaderFactoryExt factory = (HeaderFactoryExt) headerFactory;
            if (!outTransport.equalsIgnoreCase(inTransport)) {
                out.addFirst(factory.createPathHeader(createAddress(inTransport)));
            }
            out.addFirst(factory.createPathHeader(createAddress(outTransport)));
        }
        out.addFirst(headerFactory.createViaHeader(myAddress, port, outTransport, branch));
        return out;
    }

    /** transport of the top Route, else of the Request-URI */
    private static String nextHopTransport(Request request) {
        RouteHeader route = (RouteHeader) request.getHeader(RouteHeader.NAME);
        URI uri = route != null ? route.getAddress().getURI() : request.getRequestURI();
        String transport = uri instanceof SipURI ? ((SipURI) uri).getTransportParam() : null;
        return transport != null ? transport : ListeningPoint.UDP;
    }

    private void removeOwnCredentials(Request request) {
        List<Header> others = new ArrayList<Header>();
        ListIterator<?> it = request.getHeaders(ProxyAuthorizationHeader.NAME);
        while (it != null && it.hasNext()) {
            ProxyAuthorizationHeader credentials = (ProxyAuthorizationHeader) it.next();
            if (!realm.equals(credentials.getRealm())) {
                others.add(credentials);
            }
        }
        request.removeHeader(ProxyAuthorizationHeader.NAME);
        for (Header credentials : others) {
            request.addHeader(credentials);
        }
    }

    public void processResponse(ResponseEvent responseEvent) {
        Response response = responseEvent.getResponse();
        ResponseEventExt event = (ResponseEventExt) responseEvent;
        // without a client transaction corsac flags every response as a retransmission,
        // a stateless proxy cannot tell anyway
        MessageRecord record = Records.record(response, event.isRetransmission() && !stateless);
        receivedResponses.add(record);
        logger.info("proxy:" + port + " received " + record);
        ClientTransaction ct = event.getClientTransaction();
        try {
            if (stateless || ct == null) {
                // stateless proxy, or a 2xx after its client transaction is gone
                forwardResponseStatelessly(response);
                return;
            }
            if (response.getStatusCode() == Response.TRYING) {
                return;
            }
            if (branches.contains(ct)) {
                processBranchResponse(ct, response, event.isRetransmission());
            } else if (ct.getApplicationData() instanceof ServerTransaction) {
                relay((ServerTransaction) ct.getApplicationData(), response);
            }
        } catch (Exception ex) {
            logger.error("proxy: unexpected exception processing response " + response.getStatusCode(), ex);
        }
    }

    private synchronized void processBranchResponse(ClientTransaction ct, Response response, boolean retransmission)
            throws Exception {
        int status = response.getStatusCode();
        if (status < 200) {
            if (pendingCancels.remove(ct)) {
                sendCancel(ct);
            }
            if (!finalSent && !cancelledBranches.contains(ct)) {
                relay(inviteStx, response);
            }
            return;
        }
        if (retransmission) {
            if (status < 300) {
                forwardResponseStatelessly(response);
            }
            return;
        }
        finishedBranches.add(ct);
        cancelBranchTimeout(ct);
        if (status < 300) {
            if (answered) {
                relayLate2xx(response);
                return;
            }
            answered = true;
            finalSent = true;
            relay(inviteStx, response);
            pendingTargets.clear();
            if (!noCancel) {
                cancelPendingBranches(true);
            }
            return;
        }
        if (abandonedBranches.contains(ct) || answered || finalSent) {
            // 487 of a branch we gave up on, or too late
            return;
        }
        if (status < 400 && recurse && !cancelledByCaller && recurseOn(response)) {
            // a 3xx we recursed on is not a candidate
        } else {
            finalResponses.add(response);
        }
        if (status >= 600) {
            pendingTargets.clear();
            cancelPendingBranches(true);
        }
        continueSearch();
    }

    private boolean recurseOn(Response response) throws Exception {
        List<SipURI> contacts = new ArrayList<SipURI>();
        ListIterator<?> it = response.getHeaders(ContactHeader.NAME);
        while (it != null && it.hasNext()) {
            ContactHeader contact = (ContactHeader) it.next();
            if (contact.getAddress().getURI() instanceof SipURI) {
                contacts.add((SipURI) contact.getAddress().getURI());
            }
        }
        if (contacts.isEmpty()) {
            return false;
        }
        logger.info("proxy:" + port + " recursing on " + response.getStatusCode() + " to " + contacts);
        if (sequential) {
            pendingTargets.addAll(0, contacts);
        } else {
            for (SipURI contact : contacts) {
                startBranch(contact);
            }
        }
        return true;
    }

    /** next target, or the best response once no branch is left */
    private void continueSearch() throws Exception {
        if (answered || finalSent || hasLiveBranch()) {
            return;
        }
        if (!pendingTargets.isEmpty()) {
            startBranch(pendingTargets.removeFirst());
            return;
        }
        sendBestResponse();
    }

    private boolean hasLiveBranch() {
        for (ClientTransaction ct : branches) {
            if (!finishedBranches.contains(ct) && !abandonedBranches.contains(ct)) {
                return true;
            }
        }
        return false;
    }

    /** a 6xx, else the lowest class; 503 goes upstream as 500 */
    private void sendBestResponse() throws Exception {
        if (finalResponses.isEmpty()) {
            sendLocalFinal(Response.REQUEST_TIMEOUT);
            return;
        }
        Response best = null;
        for (Response response : finalResponses) {
            if (response.getStatusCode() >= 600) {
                best = response;
                break;
            }
            if (best == null || response.getStatusCode() / 100 < best.getStatusCode() / 100) {
                best = response;
            }
        }
        Response upstream = (Response) best.clone();
        upstream.removeFirst(ViaHeader.NAME);
        if (upstream.getStatusCode() == Response.SERVICE_UNAVAILABLE) {
            upstream.setStatusCode(Response.SERVER_INTERNAL_ERROR);
            upstream.setReasonPhrase("Server Internal Error");
        }
        finalSent = true;
        logger.info("proxy:" + port + " best response " + upstream.getStatusCode());
        inviteStx.sendResponse(upstream);
    }

    private void relay(ServerTransaction st, Response response) throws Exception {
        Response upstream = (Response) response.clone();
        upstream.removeFirst(ViaHeader.NAME);
        st.sendResponse(upstream);
    }

    /** every 2xx goes upstream, corsac takes the late one on the INVITE server transaction too */
    private void relayLate2xx(Response response) throws Exception {
        logger.info("proxy:" + port + " relaying a late 2xx");
        relay(inviteStx, response);
    }

    private void forwardResponseStatelessly(Response response) throws Exception {
        ViaHeader top = (ViaHeader) response.getHeader(ViaHeader.NAME);
        if (top == null || !myAddress.equals(top.getHost()) || top.getPort() != port) {
            logger.info("proxy:" + port + " dropping response not sent through this proxy");
            return;
        }
        Response upstream = (Response) response.clone();
        upstream.removeFirst(ViaHeader.NAME);
        sipProvider.sendResponse(upstream);
    }

    private boolean sendLocalFinal(int status) throws Exception {
        if (finalSent || inviteStx == null) {
            return false;
        }
        finalSent = true;
        logger.info("proxy:" + port + " sending " + status + " to the caller");
        inviteStx.sendResponse(createLocalResponse(status, inviteRequest));
        return true;
    }

    private Response createLocalResponse(int status, Request request) throws Exception {
        Response response = messageFactory.createResponse(status, request);
        ToHeader to = (ToHeader) response.getHeader(ToHeader.NAME);
        if (to.getTag() == null) {
            to.setTag(tag);
        }
        return response;
    }

    /** abandon: what the branch answers stays here */
    private void cancelPendingBranches(boolean abandon) throws Exception {
        for (ClientTransaction ct : branches) {
            if (!finishedBranches.contains(ct)) {
                cancelBranch(ct, abandon);
            }
        }
    }

    private void cancelBranch(ClientTransaction ct, boolean abandon) throws Exception {
        if (abandon) {
            abandonedBranches.add(ct);
        }
        cancelBranchTimeout(ct);
        if (!cancelledBranches.add(ct)) {
            return;
        }
        if (ct.getState() == TransactionState.PROCEEDING) {
            sendCancel(ct);
        } else {
            // no CANCEL before a provisional
            pendingCancels.add(ct);
        }
    }

    private void sendCancel(ClientTransaction ct) throws Exception {
        ClientTransaction cancel = sipProvider.getNewClientTransaction(ct.createCancel());
        transactionsCreated++;
        logger.info("proxy:" + port + " sending CANCEL to " + ct.getRequest().getRequestURI());
        cancel.sendRequest();
    }

    private void scheduleBranchTimeout(final ClientTransaction ct) {
        TimerTask task = new TimerTask() {
            @Override
            public void run() {
                try {
                    processBranchTimeout(ct);
                } catch (Throwable t) {
                    logger.error("proxy: branch timeout failed", t);
                }
            }
        };
        branchTimers.put(ct, task);
        timer.schedule(task, proxyTimeout);
    }

    private void cancelBranchTimeout(ClientTransaction ct) {
        TimerTask task = branchTimers.remove(ct);
        if (task != null) {
            task.cancel();
        }
    }

    private synchronized void processBranchTimeout(ClientTransaction ct) throws Exception {
        branchTimers.remove(ct);
        if (finishedBranches.contains(ct) || abandonedBranches.contains(ct) || answered || finalSent) {
            return;
        }
        proxyTimeouts++;
        logger.info("proxy:" + port + " branch timed out");
        cancelBranch(ct, true);
        continueSearch();
    }

    public void processTimeout(TimeoutEvent e) {
        timeoutEvents++;
        logger.info("timeout event:" + e);
    }

    public void processIOException(IOExceptionEvent e) {
        ioExceptionSeen = true;
        logger.error("proxy: IOException:" + e);
    }

    public void processTransactionTerminated(TransactionTerminatedEvent e) {
        logger.info("Transaction terminated event recieved:" + e);
    }

    public void processDialogTerminated(DialogTerminatedEvent e) {
        logger.info("dialog terminated event recieved:" + e);
    }

    public void processDialogTimeout(DialogTimeoutEvent timeoutEvent) {
        logger.info("proxy:" + port + " dialog timeout " + timeoutEvent.getReason());
        dialogTimeoutReasons.add(timeoutEvent.getReason());
    }

    public void processMessageSent(MessageExt messageSentEvent, TransactionExt transaction) {
        MessageRecord record = Records.record(messageSentEvent);
        sent.add(record);
        if (messageSentEvent instanceof Request) {
            sentRequests.add(record);
        } else {
            sentResponses.add(record);
        }
        logger.info("proxy:" + port + " sent " + record);
    }

    private boolean isMe(Address address) {
        if (!(address.getURI() instanceof SipURI)) {
            return false;
        }
        SipURI uri = (SipURI) address.getURI();
        return myAddress.equals(uri.getHost()) && uri.getPort() == port;
    }

    private Address createAddress(String transport) throws Exception {
        SipURI uri = addressFactory.createSipURI(null, myAddress);
        uri.setPort(port);
        uri.setTransportParam(transport);
        uri.setLrParam();
        return addressFactory.createAddress(uri);
    }

    private static String topBranch(Request request) {
        return ((ViaHeader) request.getHeader(ViaHeader.NAME)).getBranch();
    }

    /** same incoming branch, same outgoing branch: retransmissions and CANCEL match downstream */
    private String statelessBranch(Request request) {
        return BRANCH_MAGIC_COOKIE + "-" + Integer.toHexString((topBranch(request) + ":" + port).hashCode());
    }

    private static String fromUri(Request request) {
        return ((FromHeader) request.getHeader(FromHeader.NAME)).getAddress().getURI().toString();
    }

    private static void copyHeader(Message from, Message to, String name) {
        Header header = from.getHeader(name);
        if (header != null) {
            to.setHeader((Header) header.clone());
        }
    }

    public int getTransactionsCreated() {
        return transactionsCreated;
    }

    public int getProxyTimeouts() {
        return proxyTimeouts;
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

    public List<MessageRecord> getSentResponses() {
        return sentResponses;
    }

    public List<MessageRecord> getSent() {
        return sent;
    }

    public int getPort() {
        return port;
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
