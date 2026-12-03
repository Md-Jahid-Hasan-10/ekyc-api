package com.ekyc.api.session.otp;

/**
 * Delivers a one-time code to a customer.
 *
 * <p><strong>WHY THIS IS A PORT AND NOT A CALL INTO THE NOTIFICATION MODULE.</strong>
 * MASTER.md's task 8.3 says the API "sends an OTP via the Notification module (SMS)". That
 * module is task 9.6, and it belongs to the other developer, lives in the worker, and
 * depends on the risk module (9.4) — which is also not ours. If this task waited for it,
 * the whole of Stage 8 would sit behind somebody else's Stage 9.
 *
 * <p>So the API declares the port and ships a mock implementation, and task 9.6's real
 * provider is wired into this same port when it lands. The swap is a configuration change
 * and not a rewrite, which is the property the port exists to guarantee.
 *
 * <p><strong>WHY THE PORT DOES NOT CARRY THE CODE'S STORAGE OR ITS VERIFICATION.</strong>
 * Those are this module's job and belong to the session schema. The port does one thing —
 * put a message in front of a customer — and knowing nothing else about the OTP means the
 * real provider cannot accidentally become responsible for deciding whether a code was
 * correct.
 *
 * <p><strong>WHY THE RECEIVER IS A STRING AND NOT A CONTACT OBJECT.</strong> The sender is
 * a transport, not an address book. It is handed the address to deliver to and nothing
 * else; the decision about whether that address may be delivered to at all was made by the
 * caller, before the call.
 */
public interface OtpSender {

    /**
     * Delivers a one-time code.
     *
     * <p><strong>THE CODE IS PASSED IN PLAINTEXT, AND THAT IS THE POINT.</strong> The
     * provider has to send the actual code — there is nothing else it could send. The
     * platform stores the code HASHED and never logs it, but the value has to exist in
     * plaintext at the moment it is handed to the transport.
     *
     * <p><strong>A FAILURE TO DELIVER IS NOT AN OTP FAILURE.</strong> If the transport
     * cannot deliver, the code was never received, so the customer has no reason to be
     * refused an attempt. The sender therefore throws, and the caller decides what to do
     * — it must not record an attempt against the customer for a message the customer
     * never received.
     *
     * @param channel which channel to deliver on
     * @param recipient the address to deliver to, already normalised
     * @param code the code to deliver
     * @param purpose what the code is for, in words a template can use
     */
    void send(OtpChannel channel, String recipient, String code, String purpose);
}
