package test.unit.gov.nist.javax.sip.stack.proxy;

import java.util.ArrayList;
import java.util.List;
import java.util.ListIterator;

import javax.sip.header.AuthorizationHeader;
import javax.sip.header.CSeqHeader;
import javax.sip.header.CallIdHeader;
import javax.sip.header.ContactHeader;
import javax.sip.header.FromHeader;
import javax.sip.header.MaxForwardsHeader;
import javax.sip.header.ProxyAuthenticateHeader;
import javax.sip.header.ProxyAuthorizationHeader;
import javax.sip.header.RAckHeader;
import javax.sip.header.RSeqHeader;
import javax.sip.header.RecordRouteHeader;
import javax.sip.header.RequireHeader;
import javax.sip.header.RouteHeader;
import javax.sip.header.ToHeader;
import javax.sip.header.ViaHeader;
import javax.sip.message.Message;
import javax.sip.message.Request;
import javax.sip.message.Response;

import gov.nist.javax.sip.header.ims.PathHeader;

/** Proxy relevant bits of a message, copied out so nobody holds on to stack objects. */
final class Records {

    private Records() {
    }

    static final class MessageRecord {
        final String method;
        final long cseq;
        /** 0 for requests */
        final int status;
        final boolean rseq;
        final boolean rack;
        final boolean require100rel;
        final boolean proxyAuthenticate;
        final boolean proxyAuthorization;
        /** response of the Authorization header, null when none */
        final String authorizationResponse;
        /** -1 when no Max-Forwards header */
        final int maxForwards;
        final boolean retransmission;
        /** System.nanoTime() when recorded, to order what different parties saw */
        final long time = System.nanoTime();

        // routing bits, to check what the proxy changes
        final String callId;
        /** null for responses */
        final String requestUri;
        final String fromUri;
        final String fromTag;
        final String toTag;
        /** Via sent-by values as host:port, top first */
        final List<String> viaSentBys;
        /** Via branches, top first */
        final List<String> viaBranches;
        /** top Via as host:port */
        final String viaSentBy;
        final String viaBranch;
        /** Contact URI, null when none */
        final String contact;
        /** Route URIs in header order */
        final List<String> routes;
        /** Record-Route URIs in header order */
        final List<String> recordRoutes;
        /** Path URIs in header order */
        final List<String> paths;

        MessageRecord(Message message, boolean retransmission) {
            CSeqHeader cseqHeader = (CSeqHeader) message.getHeader(CSeqHeader.NAME);
            status = message instanceof Response ? ((Response) message).getStatusCode() : 0;
            method = cseqHeader != null ? cseqHeader.getMethod()
                    : (message instanceof Request ? ((Request) message).getMethod() : null);
            cseq = cseqHeader != null ? cseqHeader.getSeqNumber() : -1;
            rseq = message.getHeader(RSeqHeader.NAME) != null;
            rack = message.getHeader(RAckHeader.NAME) != null;
            require100rel = hasOptionTag(message, RequireHeader.NAME, "100rel");
            proxyAuthenticate = message.getHeader(ProxyAuthenticateHeader.NAME) != null;
            proxyAuthorization = message.getHeader(ProxyAuthorizationHeader.NAME) != null;
            AuthorizationHeader authorization = (AuthorizationHeader) message.getHeader(AuthorizationHeader.NAME);
            authorizationResponse = authorization != null ? authorization.getResponse() : null;
            MaxForwardsHeader maxForwardsHeader = (MaxForwardsHeader) message.getHeader(MaxForwardsHeader.NAME);
            maxForwards = maxForwardsHeader != null ? maxForwardsHeader.getMaxForwards() : -1;
            this.retransmission = retransmission;

            CallIdHeader callIdHeader = (CallIdHeader) message.getHeader(CallIdHeader.NAME);
            callId = callIdHeader != null ? callIdHeader.getCallId() : null;
            requestUri = message instanceof Request ? ((Request) message).getRequestURI().toString() : null;
            FromHeader from = (FromHeader) message.getHeader(FromHeader.NAME);
            fromUri = from != null ? from.getAddress().getURI().toString() : null;
            fromTag = from != null ? from.getTag() : null;
            ToHeader to = (ToHeader) message.getHeader(ToHeader.NAME);
            toTag = to != null ? to.getTag() : null;
            viaSentBys = new ArrayList<String>();
            viaBranches = new ArrayList<String>();
            ListIterator<?> vias = message.getHeaders(ViaHeader.NAME);
            while (vias != null && vias.hasNext()) {
                ViaHeader via = (ViaHeader) vias.next();
                viaSentBys.add(via.getHost() + ":" + via.getPort());
                viaBranches.add(via.getBranch());
            }
            viaSentBy = viaSentBys.isEmpty() ? null : viaSentBys.get(0);
            viaBranch = viaBranches.isEmpty() ? null : viaBranches.get(0);
            ContactHeader contactHeader = (ContactHeader) message.getHeader(ContactHeader.NAME);
            contact = contactHeader != null ? contactHeader.getAddress().getURI().toString() : null;
            routes = uris(message.getHeaders(RouteHeader.NAME));
            recordRoutes = uris(message.getHeaders(RecordRouteHeader.NAME));
            paths = uris(message.getHeaders(PathHeader.NAME));
        }

        private static List<String> uris(ListIterator<?> headers) {
            List<String> out = new ArrayList<String>();
            while (headers != null && headers.hasNext()) {
                Object h = headers.next();
                if (h instanceof RouteHeader) {
                    out.add(((RouteHeader) h).getAddress().getURI().toString());
                } else if (h instanceof RecordRouteHeader) {
                    out.add(((RecordRouteHeader) h).getAddress().getURI().toString());
                } else if (h instanceof PathHeader) {
                    out.add(((PathHeader) h).getAddress().getURI().toString());
                }
            }
            return out;
        }

        boolean isRequest() {
            return status == 0;
        }

        /** method for requests, status/method for responses */
        String name() {
            return isRequest() ? method : status + "/" + method;
        }

        @Override
        public String toString() {
            return name() + " cseq=" + cseq + (rseq ? " RSeq" : "") + (rack ? " RAck" : "")
                    + (require100rel ? " Require:100rel" : "") + " toTag=" + toTag + " via=" + viaSentBys
                    + (routes.isEmpty() ? "" : " Route=" + routes)
                    + (recordRoutes.isEmpty() ? "" : " Record-Route=" + recordRoutes)
                    + (paths.isEmpty() ? "" : " Path=" + paths) + (contact != null ? " Contact=" + contact : "")
                    + (retransmission ? " RETRANS" : "");
        }
    }

    static MessageRecord record(Message message) {
        return new MessageRecord(message, false);
    }

    static MessageRecord record(Message message, boolean retransmission) {
        return new MessageRecord(message, retransmission);
    }

    static boolean hasOptionTag(Message message, String headerName, String tag) {
        ListIterator<?> it = message.getHeaders(headerName);
        while (it != null && it.hasNext()) {
            Object h = it.next();
            if (h instanceof RequireHeader && tag.equalsIgnoreCase(((RequireHeader) h).getOptionTag())) {
                return true;
            }
        }
        return false;
    }

    static List<MessageRecord> requests(List<MessageRecord> records, String method) {
        List<MessageRecord> out = new ArrayList<MessageRecord>();
        synchronized (records) {
            for (MessageRecord r : records) {
                if (r.isRequest() && method.equals(r.method)) {
                    out.add(r);
                }
            }
        }
        return out;
    }

    static List<MessageRecord> responses(List<MessageRecord> records, int status, String method) {
        List<MessageRecord> out = new ArrayList<MessageRecord>();
        synchronized (records) {
            for (MessageRecord r : records) {
                if (!r.isRequest() && r.status == status && method.equals(r.method)) {
                    out.add(r);
                }
            }
        }
        return out;
    }

    /** names in arrival order, retransmissions left out */
    static List<String> names(List<MessageRecord> records) {
        List<String> out = new ArrayList<String>();
        synchronized (records) {
            for (MessageRecord r : records) {
                if (!r.retransmission) {
                    out.add(r.name());
                }
            }
        }
        return out;
    }
}
