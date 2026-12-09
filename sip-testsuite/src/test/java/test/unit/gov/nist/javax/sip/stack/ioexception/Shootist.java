package test.unit.gov.nist.javax.sip.stack.ioexception;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import javax.sip.ClientTransaction;
import javax.sip.Dialog;
import javax.sip.DialogTerminatedEvent;
import javax.sip.IOExceptionEvent;
import javax.sip.ListeningPoint;
import javax.sip.RequestEvent;
import javax.sip.ResponseEvent;
import javax.sip.SipProvider;
import javax.sip.SipStack;
import javax.sip.TimeoutEvent;
import javax.sip.Transaction;
import javax.sip.TransactionTerminatedEvent;
import javax.sip.address.Address;
import javax.sip.address.AddressFactory;
import javax.sip.address.SipURI;
import javax.sip.header.CSeqHeader;
import javax.sip.header.HeaderFactory;
import javax.sip.header.ViaHeader;
import javax.sip.message.MessageFactory;
import javax.sip.message.Request;
import javax.sip.message.Response;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import gov.nist.javax.sip.DialogTimeoutEvent;
import gov.nist.javax.sip.IOExceptionEventExt;
import gov.nist.javax.sip.SipListenerExt;
import gov.nist.javax.sip.TransactionExt;
import gov.nist.javax.sip.message.MessageExt;
import gov.nist.javax.sip.message.SIPRequest;
import test.tck.msgflow.callflows.ProtocolObjects;
import test.tck.msgflow.callflows.TestAssertion;

/**
 * This class is a UAC template. Shootist is the guy that shoots and shootme is
 * the guy that gets shot.
 * Failing transaction carries application data, cleared on TransactionTerminatedEvent.
 */
public class Shootist implements SipListenerExt {

    private static final Logger logger = LogManager.getLogger(Shootist.class);
    private static final String myAddress = "127.0.0.1";
    private static final String transport = "udp";

    static final String TERMINATED = "TransactionTerminated";
    static final String IO_EXCEPTION = "IOException";

    /** TEST-NET-1, see MessageProcessorMode.OIO */
    static final String UNREACHABLE = "192.0.2.1";
    /** over MessageProcessorMode.MAX_UDP_MESSAGE_SIZE */
    static final int TOO_LONG_BODY = 2000;

    private final int port;
    private final int peerPort;
    private final MessageProcessorMode mode;

    private final AddressFactory addressFactory;
    private final HeaderFactory headerFactory;
    private final MessageFactory messageFactory;
    private final SipStack sipStack;
    private SipProvider sipProvider;

    /** T1 in ms for the failing transaction, 0 for the stack default */
    public int retransmitTimer;
    /** time spent in processIOException */
    public long ioExceptionDelay;

    /** transaction of the failing request */
    private volatile Transaction watched;
    private volatile Dialog dialog;

    /** events of the watched transaction, in delivery order */
    private final List<String> events = Collections.synchronizedList(new ArrayList<String>());
    /** per IOExceptionEvent: application data still on the failed request's transaction */
    private final List<Boolean> ioExceptionAppData = Collections.synchronizedList(new ArrayList<Boolean>());

    private volatile boolean inviteOkSeen;


    public Shootist(int port, int peerPort, MessageProcessorMode mode) {
        this.port = port;
        this.peerPort = peerPort;
        this.mode = mode;
        ProtocolObjects protocolObjects = new ProtocolObjects("shootist-" + port, "gov.nist", transport, true, false,
                false, mode.stackProperties());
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

    /** INVITE to the shootme, sets up the dialog */
    public void sendInvite() throws Exception {
        ClientTransaction ct = sipProvider.getNewClientTransaction(createInvite());
        logger.info("shootist:" + port + " sending INVITE");
        ct.sendRequest();
    }

    /** INVITE that fails to go out */
    public void sendFailingInvite() throws Exception {
        Request invite = createInvite();
        makeUnsendable(invite);
        ClientTransaction ct = watch(sipProvider.getNewClientTransaction(invite));
        logger.info("shootist:" + port + " sending failing INVITE");
        ct.sendRequest();
    }

    /** INFO in the dialog that fails to go out */
    public void sendFailingInfo() throws Exception {
        Request info = dialog.createRequest(Request.INFO);
        makeUnsendable(info);
        ClientTransaction ct = watch(sipProvider.getNewClientTransaction(info));
        logger.info("shootist:" + port + " sending failing INFO");
        dialog.sendRequest(ct);
    }

    private Request createInvite() throws Exception {
        SipURI requestUri = addressFactory.createSipURI("shootme", myAddress);
        requestUri.setPort(peerPort);
        requestUri.setTransportParam(transport);
        SipURI fromUri = addressFactory.createSipURI("shootist", myAddress);
        fromUri.setPort(port);
        Address fromAddress = addressFactory.createAddress(fromUri);
        List<ViaHeader> vias = new ArrayList<ViaHeader>();
        vias.add(headerFactory.createViaHeader(myAddress, port, transport, null));
        Request request = messageFactory.createRequest(requestUri, Request.INVITE, sipProvider.getNewCallId(),
                headerFactory.createCSeqHeader(1L, Request.INVITE),
                headerFactory.createFromHeader(fromAddress, "shootist"),
                headerFactory.createToHeader(addressFactory.createAddress(requestUri), null), vias,
                headerFactory.createMaxForwardsHeader(70));
        request.addHeader(headerFactory.createContactHeader(fromAddress));
        return request;
    }

    /** OIO, NIO: Request-URI to UNREACHABLE, getNewClientTransaction takes the hop from it. Netty: body over the limit. */
    private void makeUnsendable(Request request) throws Exception {
        if (mode == MessageProcessorMode.NETTY) {
            char[] body = new char[TOO_LONG_BODY];
            Arrays.fill(body, 'x');
            request.setContent(new String(body), headerFactory.createContentTypeHeader("text", "plain"));
        } else {
            SipURI requestUri = (SipURI) request.getRequestURI().clone();
            requestUri.setHost(UNREACHABLE);
            request.setRequestURI(requestUri);
        }
    }

    private ClientTransaction watch(ClientTransaction ct) throws Exception {
        ct.setApplicationData(Boolean.TRUE);
        if (retransmitTimer > 0) {
            ct.setRetransmitTimer(retransmitTimer);
        }
        watched = ct;
        return ct;
    }

    public void processIOException(IOExceptionEvent e) {
        events.add(IO_EXCEPTION);
        logger.info("shootist:" + port + " IOException:" + e);
        try {
            if (ioExceptionDelay > 0) {
                Thread.sleep(ioExceptionDelay);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        Transaction tx = null;
        if (e instanceof IOExceptionEventExt && ((IOExceptionEventExt) e).getMessage() instanceof SIPRequest) {
            tx = (Transaction) ((SIPRequest) ((IOExceptionEventExt) e).getMessage()).getTransaction();
        }
        ioExceptionAppData.add(Boolean.valueOf(tx != null && tx.getApplicationData() != null));
    }

    public void processTransactionTerminated(TransactionTerminatedEvent e) {
        Transaction tx = e.isServerTransaction() ? e.getServerTransaction() : e.getClientTransaction();
        if (tx != watched) {
            return;
        }
        events.add(TERMINATED);
        logger.info("shootist:" + port + " watched transaction terminated");
        tx.setApplicationData(null);
    }

    public void processResponse(ResponseEvent responseEvent) {
        Response response = responseEvent.getResponse();
        CSeqHeader cseq = (CSeqHeader) response.getHeader(CSeqHeader.NAME);
        logger.info("shootist:" + port + " received " + response.getStatusCode() + " " + cseq.getMethod());
        if (response.getStatusCode() != Response.OK || !Request.INVITE.equals(cseq.getMethod())) {
            return;
        }
        try {
            Dialog okDialog = responseEvent.getDialog();
            okDialog.sendAck(okDialog.createAck(cseq.getSeqNumber()));
            dialog = okDialog;
            inviteOkSeen = true;
        } catch (Exception ex) {
            logger.error("shootist: could not send ACK", ex);
        }
    }

    public void processRequest(RequestEvent requestEvent) {
    }

    public void processMessageSent(MessageExt messageSentEvent, TransactionExt transaction) {
    }

    public void processDialogTimeout(DialogTimeoutEvent timeoutEvent) {
    }

    public void processTimeout(TimeoutEvent e) {
        logger.info("timeout event:" + e);
    }

    public void processDialogTerminated(DialogTerminatedEvent e) {
        logger.info("dialog terminated event recieved:" + e);
    }

    public List<String> getEvents() {
        synchronized (events) {
            return new ArrayList<String>(events);
        }
    }

    public List<Boolean> getIoExceptionAppData() {
        synchronized (ioExceptionAppData) {
            return new ArrayList<Boolean>(ioExceptionAppData);
        }
    }

    public TestAssertion getInviteOkAssertion() {
        return new TestAssertion() {
            @Override
            public boolean assertCondition() {
                return inviteOkSeen;
            }
        };
    }

    public TestAssertion getTerminatedAssertion() {
        return new TestAssertion() {
            @Override
            public boolean assertCondition() {
                return getEvents().contains(TERMINATED);
            }
        };
    }

    /** slow listener done with every IOExceptionEvent */
    public TestAssertion getIoExceptionsHandledAssertion() {
        return new TestAssertion() {
            @Override
            public boolean assertCondition() {
                return getIoExceptionAppData().size() == Collections.frequency(getEvents(), IO_EXCEPTION);
            }
        };
    }

    public void stop() {
        sipStack.stop();
    }
}
