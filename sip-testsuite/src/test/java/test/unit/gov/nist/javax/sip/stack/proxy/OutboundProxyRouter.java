package test.unit.gov.nist.javax.sip.stack.proxy;

import java.util.ListIterator;

import javax.sip.SipException;
import javax.sip.SipStack;
import javax.sip.address.Hop;
import javax.sip.message.Request;

import gov.nist.javax.sip.stack.DefaultRouter;
import test.tck.msgflow.callflows.NonSipUriRouter;

/**
 * Router of a UA that sends its REGISTERs to its outbound proxy whatever their Route says;
 * Needs javax.sip.OUTBOUND_PROXY and javax.sip.USE_ROUTER_FOR_ALL_URIS=true.
 */
public class OutboundProxyRouter extends NonSipUriRouter {

    private final DefaultRouter outboundProxy;
    private final DefaultRouter defaultRouter;

    public OutboundProxyRouter(SipStack sipStack, String outboundProxy) {
        super(sipStack, outboundProxy);
        this.outboundProxy = new DefaultRouter(sipStack, outboundProxy);
        this.defaultRouter = new DefaultRouter(sipStack, null);
    }

    @Override
    public Hop getOutboundProxy() {
        return outboundProxy.getOutboundProxy();
    }

    @Override
    public ListIterator<Hop> getNextHops(Request request) {
        throw new UnsupportedOperationException("not used by corsac");
    }

    @Override
    public Hop getNextHop(Request request) throws SipException {
        if (Request.REGISTER.equals(request.getMethod())) {
            return outboundProxy.getOutboundProxy();
        }
        return defaultRouter.getNextHop(request);
    }
}
