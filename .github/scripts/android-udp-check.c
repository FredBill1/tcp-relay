#include <arpa/inet.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>

static struct sockaddr_in loopback(const char *port) {
    return (struct sockaddr_in) {
        .sin_family = AF_INET,
        .sin_port = htons(atoi(port)),
        .sin_addr = { .s_addr = htonl(INADDR_LOOPBACK) },
    };
}

int main(int argc, char **argv) {
    if (argc != 3) {
        fprintf(stderr, "Usage: android-udp-check LISTEN_PORT TARGET_PORT\n");
        return 2;
    }

    struct sockaddr_in relay = loopback(argv[1]);
    struct sockaddr_in target = loopback(argv[2]);
    struct timeval deadline = { .tv_sec = 1 };
    int client = socket(AF_INET, SOCK_DGRAM, 0);
    int upstream = socket(AF_INET, SOCK_DGRAM, 0);
    if (client < 0 || upstream < 0
        || setsockopt(client, SOL_SOCKET, SO_RCVTIMEO, &deadline, sizeof(deadline)) < 0
        || setsockopt(upstream, SOL_SOCKET, SO_RCVTIMEO, &deadline, sizeof(deadline)) < 0
        || bind(upstream, (struct sockaddr *)&target, sizeof(target)) < 0
        || connect(client, (struct sockaddr *)&relay, sizeof(relay)) < 0) {
        perror("Prepare UDP fixture");
        return 1;
    }

    unsigned char request[1200];
    for (size_t i = 0; i < sizeof(request); ++i) {
        request[i] = (unsigned char)i;
    }
    const ssize_t request_size = sizeof(request);
    if (send(client, request, sizeof(request), 0) != request_size) {
        perror("Send request to relay");
        return 1;
    }

    unsigned char received[sizeof(request) + 1];
    struct sockaddr_in peer;
    socklen_t peer_size = sizeof(peer);
    if (recvfrom(upstream, received, sizeof(received), 0,
                 (struct sockaddr *)&peer, &peer_size) != request_size
        || memcmp(request, received, sizeof(request)) != 0) {
        fprintf(stderr, "Upstream did not receive the request datagram\n");
        return 1;
    }

    request[0] = 255;
    if (sendto(upstream, request, sizeof(request), 0,
               (struct sockaddr *)&peer, peer_size) != request_size
        || recv(client, received, sizeof(received), 0) != request_size
        || memcmp(request, received, sizeof(request)) != 0) {
        fprintf(stderr, "Client did not receive the response datagram\n");
        return 1;
    }

    puts("UDP round trip succeeded");
    return 0;
}
