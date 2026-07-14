package io.github.ghostcode94.gateway.app;

import io.github.ghostcode94.gateway.runtime.ktor.Http1RequestOriginExtractor;
import io.github.ghostcode94.gateway.runtime.ktor.RequestOriginExtractor;
import io.github.ghostcode94.gateway.runtime.ktor.TrustedRequestOrigin;
import io.ktor.http.HttpHeaders;
import io.ktor.server.application.ApplicationCall;
import io.ktor.server.netty.http2.NettyHttp2ApplicationRequest;
import io.netty.channel.Channel;
import io.netty.handler.ssl.SslHandler;
import java.util.List;
import java.util.stream.Collectors;

/** Netty-specific raw HTTP/2 pseudoheader and transport adapter. */
public final class NettyRequestOriginExtractor implements RequestOriginExtractor {
    public static final NettyRequestOriginExtractor INSTANCE = new NettyRequestOriginExtractor();

    private NettyRequestOriginExtractor() {
    }

    @Override
    public TrustedRequestOrigin extract(ApplicationCall call) {
        if (!(call.getRequest() instanceof NettyHttp2ApplicationRequest request)) {
            return Http1RequestOriginExtractor.INSTANCE.extract(call);
        }

        List<String> ordinaryHosts = request.getHeaders().getAll(HttpHeaders.Host);
        return NettyHttp2AuthorityResolver.INSTANCE.resolve(
                toStrings(request.getNettyHeaders().getAll(":authority")),
                ordinaryHosts == null ? List.of() : ordinaryHosts,
                toStrings(request.getNettyHeaders().getAll(":scheme")),
                toStrings(request.getNettyHeaders().getAll(":method")),
                toStrings(request.getNettyHeaders().getAll(":path")),
                isTls(request.getContext().channel()) ? "https" : "http"
        );
    }

    private static List<String> toStrings(List<CharSequence> values) {
        return values.stream().map(CharSequence::toString).collect(Collectors.toUnmodifiableList());
    }

    private static boolean isTls(Channel channel) {
        for (Channel current = channel; current != null; current = current.parent()) {
            if (current.pipeline().get(SslHandler.class) != null) {
                return true;
            }
        }
        return false;
    }
}
