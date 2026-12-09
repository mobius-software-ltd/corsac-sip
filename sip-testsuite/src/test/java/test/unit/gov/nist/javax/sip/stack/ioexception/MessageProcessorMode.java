package test.unit.gov.nist.javax.sip.stack.ioexception;

import java.util.Properties;

import gov.nist.javax.sip.stack.transports.processors.netty.NettyMessageProcessorFactory;
import gov.nist.javax.sip.stack.transports.processors.nio.NioMessageProcessorFactory;
import gov.nist.javax.sip.stack.transports.processors.oio.OIOMessageProcessorFactory;

/**
 * Message processor of the shootist stack.
 */
public enum MessageProcessorMode {

    /** 127.0.0.1 to Shootist.UNREACHABLE fails with EINVAL */
    OIO,
    /** UDP goes through the OIO processor */
    NIO,
    /** only MessageTooLongException reaches the transaction */
    NETTY;

    /** INVITE and ACK fit, Shootist.TOO_LONG_BODY does not */
    static final int MAX_UDP_MESSAGE_SIZE = 1000;

    /**
     * Factory, size limit for Netty
     */
    public Properties stackProperties() {
        Properties properties = new Properties();
        // ProtocolObjects sets 1: one worker runs the retransmission only after the listener returns
        properties.setProperty("gov.nist.javax.sip.THREAD_POOL_SIZE", "-1");
        switch (this) {
        case OIO:
            properties.setProperty("gov.nist.javax.sip.MESSAGE_PROCESSOR_FACTORY",
                    OIOMessageProcessorFactory.class.getName());
            break;
        case NIO:
            properties.setProperty("gov.nist.javax.sip.MESSAGE_PROCESSOR_FACTORY",
                    NioMessageProcessorFactory.class.getName());
            break;
        default:
            properties.setProperty("gov.nist.javax.sip.MESSAGE_PROCESSOR_FACTORY",
                    NettyMessageProcessorFactory.class.getName());
            properties.setProperty("gov.nist.javax.sip.MAX_UDP_MESSAGE_SIZE",
                    Integer.toString(MAX_UDP_MESSAGE_SIZE));
            break;
        }
        return properties;
    }
}
