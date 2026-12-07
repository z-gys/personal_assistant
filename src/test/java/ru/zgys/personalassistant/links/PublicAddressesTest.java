package ru.zgys.personalassistant.links;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetAddress;
import java.util.List;
import org.junit.jupiter.api.Test;

class PublicAddressesTest {
    @Test
    void restrictsDownloadDestinationsToGlobalUnicast() throws Exception {
        for (String ip : List.of("127.0.0.1", "198.18.0.0", "198.19.255.255", "192.0.2.10", "100.64.0.1",
                "169.254.1.1", "2001:2::1", "2001:db8::1", "2002::1", "3fff:fff::1", "64:ff9b::1", "fc00::1")) {
            assertThat(PublicAddresses.allows(InetAddress.getByName(ip))).as(ip).isFalse();
        }
        for (String ip : List.of("1.1.1.1", "198.20.0.1", "2606:4700:4700::1111", "2001:4860:4860::8888")) {
            assertThat(PublicAddresses.allows(InetAddress.getByName(ip))).as(ip).isTrue();
        }
    }
}
