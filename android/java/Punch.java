package studio.minigames.codexremote;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.regex.*;
import javax.net.ssl.*;
import org.json.JSONObject;

final class Punch {
    // Use a separate HTTPS connection so the running relay stream never has to move or pause.
    static SSLSocket open(JSONObject routes, String pin, String nonce) throws Exception {
        String url=routes.getString("url");
        String ticket=routes.getString("ticket");
        if (!url.matches("wss://[a-zA-Z0-9.-]{1,253}") || !ticket.matches("[0-9a-f]{64}"))
            throw new IOException("无效的中继配置");
        String host=url.substring(6);
        InetSocketAddress peer;
        SocketAddress local;
        try (Socket raw=new Socket()) {
            raw.setReuseAddress(true);
            raw.connect(new InetSocketAddress(host,443),4000);
            local=raw.getLocalSocketAddress();
            SSLSocketFactory factory=(SSLSocketFactory)SSLSocketFactory.getDefault();
            try (SSLSocket https=(SSLSocket)factory.createSocket(raw,host,443,true)) {
                SSLParameters options=https.getSSLParameters();
                options.setEndpointIdentificationAlgorithm("HTTPS");
                https.setSSLParameters(options);
                https.setSoTimeout(8000);
                https.startHandshake();
                String request="GET /p2p/phone HTTP/1.1\r\nHost: "+host+"\r\nAuthorization: Bearer "+ticket+
                        "\r\nX-Punch: "+nonce+"\r\nConnection: close\r\n\r\n";
                https.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
                peer=endpoint(https.getInputStream());
            }
        }
        for (int delay:new int[]{0,250,600}) {
            if (delay>0) Thread.sleep(delay);
            Socket direct=new Socket();
            try {
                direct.setReuseAddress(true);
                direct.bind(local);
                direct.connect(peer,5000);
                direct.setKeepAlive(true);
                return Link.secure(direct,pin,true);
            } catch (ConnectException refused) {
                Link.close(direct);
            } catch (Exception failure) {
                Link.close(direct);
                throw failure;
            }
        }
        throw new ConnectException("对端不可达");
    }

    private static InetSocketAddress endpoint(InputStream stream) throws IOException {
        BufferedInputStream in=new BufferedInputStream(stream);
        StringBuilder header=new StringBuilder();
        while (header.length()<8192) {
            int b=in.read();
            if (b<0) throw new EOFException();
            header.append((char)b);
            if (b=='\n' && header.indexOf("\r\n\r\n")>=0) break;
        }
        Matcher peer=Pattern.compile("(?im)^X-Peer: ((?:[0-9]{1,3}\\.){3}[0-9]{1,3}):([0-9]{4,5})$").matcher(header);
        if (!header.toString().startsWith("HTTP/1.1 200 ") || !peer.find()) throw new IOException("没有对端");
        InetAddress ip=InetAddress.getByName(peer.group(1));
        int port=Integer.parseInt(peer.group(2));
        if (port<1024 || port>65535 || ip.isAnyLocalAddress() || ip.isLoopbackAddress() ||
                ip.isSiteLocalAddress() || ip.isLinkLocalAddress() || ip.isMulticastAddress())
            throw new IOException("无效的对端");
        return new InetSocketAddress(ip,port);
    }
}
