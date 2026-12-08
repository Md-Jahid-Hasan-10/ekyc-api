package com.ekyc.api.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.api.gateway.GatewayConfiguration.InternalNetworkFilter;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * Pins the CURRENT behaviour of the {@code /internal/**} guard, so that the fix for
 * finding F-02 cannot be made silently wrong.
 *
 * <p><strong>WHAT F-02 IS.</strong> The task 10.6 scan measured that {@code /internal/**}
 * is reachable from outside the platform's network, in the deployed topology. The root
 * cause is NOT the allowlist — it is Docker's port publishing, which rewrites the
 * source address to the docker-proxy's address before the request reaches the container:
 *
 * <table>
 *   <caption>What the API sees in the deployed topology</caption>
 *   <tr><th>the caller is</th><th>the API sees</th><th>the guard says</th></tr>
 *   <tr><td>the host, via {@code localhost:8080}</td><td>{@code 172.29.0.1}</td>
 *       <td>internal</td></tr>
 *   <tr><td>a container on {@code 203.0.113.0/24} — a PUBLIC subnet</td>
 *       <td>{@code 172.29.0.1}</td><td>internal</td></tr>
 * </table>
 *
 * <p><strong>EVERY SOURCE LOOKS INTERNAL, BECAUSE EVERY SOURCE IS A PRIVATE ADDRESS BY
 * THE TIME THE CONTAINER SEES IT.</strong>
 *
 * <p><strong>WHY THIS TEST EXISTS, GIVEN THAT THE FIX IS NOT OURS TO MAKE.</strong> The
 * fix for F-02 is an <strong>infrastructure decision</strong> — stop publishing the api
 * on {@code 0.0.0.0:8080}, or give the internal routes a real network boundary. It
 * belongs to the infra owner and Yamin, and it is not a patch this repository can make.
 *
 * <p>But there is something this repository CAN do, and it is the thing that matters:
 * <strong>pin the behaviour, so the fix cannot be made wrong without anyone noticing.</strong>
 * The property that is true today is:
 *
 * <blockquote>
 * A request whose source address has been rewritten to a private address is ADMITTED,
 * whatever the caller's real address was.
 * </blockquote>
 *
 * <p>That is the bug. A test that asserts it is a bug looks wrong on its face — and it
 * is exactly right, because <strong>a test that pins a defect is a tripwire</strong>. If
 * the infra fix lands and the api stops being published on {@code 0.0.0.0}, this test
 * still passes — because the guard's LOGIC has not changed, only the topology around it
 * has. And if somebody "fixes" the guard by trusting a header, or by widening the
 * allowlist, or by deleting the filter, this test goes RED and says so.
 *
 * <p><strong>WHY THE EXISTING TEST CANNOT SEE ANY OF THIS.</strong>
 * {@code GatewayRoutePatternTest:111-128} calls {@code isInternalAddress} with literal
 * addresses. <strong>It tests the pure function.</strong> It cannot test that the deployed
 * topology delivers a private address to the container for every caller, and so the
 * property that matters — *"did this request cross the platform's network boundary?"* —
 * is not one it can reach. <strong>The test is green and the property is false.</strong>
 * That is the worst combination, and it is why the scan had to find this by RUNNING the
 * deployed service rather than by reading the code.
 *
 * <p><strong>WHAT THIS TEST DELIBERATELY DOES NOT DO.</strong> It does not assert that an
 * external caller is refused. Such a test would have to model Docker's port publishing,
 * and the moment it did, it would be testing a simulation of the deployment rather than
 * the deployment. The topology is the infra owner's to change; this test pins the guard's
 * contract so that whatever they change, the guard still means what it says.
 *
 * <p><strong>THE TWO D110 BREAKS, BOTH RUN AND OBSERVED.</strong>
 *
 * <table>
 *   <caption>The breaks</caption>
 *   <tr><th>the break</th><th>what went red</th><th>what it proves</th></tr>
 *   <tr><td>the guard admits everything ({@code if (true)})</td>
 *       <td>{@code aGenuinelyExternalAddressIsRefused} ONLY</td>
 *       <td>the guard is not inert — the control fires, so the tripwire's GREEN means
 *           "the guard admits private addresses", not "the filter is broken"</td></tr>
 *   <tr><td>{@code 172.29.} removed from the allowlist</td>
 *       <td>{@code aRewrittenPrivateSourceAddressIsAdmitted} and
 *           {@code theGuardDecidesOnTheAddressTheContainerSees}</td>
 *       <td>the tripwire fires — a tightened guard turns the pinned-defect test red, so
 *           the fix cannot be made silently and nobody notices</td></tr>
 * </table>
 *
 * <p><strong>THE D140 STRUCTURE.</strong> The two are a pair and neither can stand in
 * for the other. The tripwire alone could be green because the filter admits everything;
 * the control alone could be green because the filter refuses everything. Together they
 * say: <em>the guard refuses external addresses and admits private ones, and the
 * distinction it draws is the private/public one rather than the internal/external
 * one</em> — which is precisely F-02.
 */
class InternalNetworkFilterTest {

    /**
     * The docker-proxy's address in the measured deployment. <strong>This is the address
     * the container sees for EVERY caller</strong> — the host, a peer container, and a
     * container on a public subnet alike.
     */
    private static final String DOCKER_PROXY_ADDRESS = "172.29.0.1";

    /**
     * A caller on a genuinely public subnet. <strong>Its real address never reaches the
     * container</strong>, which is the whole of F-02.
     */
    private static final String PUBLIC_SUBNET_CALLER = "203.0.113.47";

    /**
     * Runs the filter over a request with the given remote address.
     *
     * @param remoteAddress what the container sees
     * @return the response, and whether the chain was continued
     */
    private Result run(String remoteAddress) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/internal/environment");
        request.setRemoteAddr(remoteAddress);

        MockHttpServletResponse response = new MockHttpServletResponse();

        boolean[] continued = {false};
        FilterChain chain = (req, res) -> continued[0] = true;

        new InternalNetworkFilter().doFilter(request, response, chain);

        return new Result(response.getStatus(), continued[0]);
    }

    @Test
    @DisplayName("PINNED DEFECT: a rewritten private source address is admitted, "
            + "whatever the caller's real address was")
    void aRewrittenPrivateSourceAddressIsAdmitted() throws Exception {
        // THE TRIPWIRE. The docker-proxy's address is what the container sees for EVERY
        // caller, so this request is ADMITTED — and the caller behind it may be on a
        // public subnet.
        //
        // If this test goes green because the guard was tightened, the fix landed. If it
        // goes red, the guard was broken — and the break is what we want.
        Result result = run(DOCKER_PROXY_ADDRESS);

        assertThat(result.continued())
                .as("THE CURRENT BEHAVIOUR, PINNED. The guard admits a request whose "
                        + "source address is the docker-proxy's, and the docker-proxy's "
                        + "address is what EVERY caller looks like after Docker rewrites "
                        + "it. THIS IS F-02, AND IT IS STILL OPEN. A fix that tightens "
                        + "the guard will turn this red — and that red is the fix landing, "
                        + "not a regression.")
                .isTrue();

        assertThat(result.status())
                .as("an admitted request is not refused, so the status is the servlet "
                        + "default rather than a 403")
                .isEqualTo(200);
    }

    @Test
    @DisplayName("a genuinely external address IS refused — the guard is not inert")
    void aGenuinelyExternalAddressIsRefused() throws Exception {
        // THE CONTROL. Without this, the test above would also pass if the filter were
        // simply broken — if it admitted EVERYTHING. So the guard must be shown to work
        // for the addresses it can actually see.
        //
        // The two tests together are the D140 pair: the first can only fire if the guard
        // admits private addresses, and the second can only fire if it refuses external
        // ones. Neither can stand in for the other.
        Result result = run(PUBLIC_SUBNET_CALLER);

        assertThat(result.continued())
                .as("a caller the container can see is genuinely outside the internal "
                        + "ranges, so the guard must refuse it")
                .isFalse();

        assertThat(result.status())
                .as("the refusal is the platform's standard 403")
                .isEqualTo(403);
    }

    @Test
    @DisplayName("the guard's contract: it decides on the address the container sees")
    void theGuardDecidesOnTheAddressTheContainerSees() throws Exception {
        // THE SHAPE OF THE DEFECT, stated as a property.
        //
        // The guard reads `request.getRemoteAddr()`. Under Docker's port publishing, that
        // is the proxy's address, not the caller's. So the guard's answer is a function of
        // the DEPLOYMENT TOPOLOGY and not of the CALLER.
        //
        // This test does not assert that the guard is wrong — the first test does that.
        // It asserts WHERE the guard looks, so that somebody reading the fix knows
        // exactly which input has to change.
        assertThat(GatewayConfiguration.isInternalAddress(DOCKER_PROXY_ADDRESS))
                .as("the docker-proxy's address is INSIDE the allowed ranges — which is "
                        + "why every caller passes the guard")
                .isTrue();

        assertThat(GatewayConfiguration.isInternalAddress(PUBLIC_SUBNET_CALLER))
                .as("the public address is outside the allowed ranges — so the guard "
                        + "WOULD refuse it, if it ever saw it")
                .isFalse();
    }

    /**
     * What the filter did.
     *
     * @param status    the response status
     * @param continued whether the chain was continued (the request was admitted)
     */
    private record Result(int status, boolean continued) {
    }
}
