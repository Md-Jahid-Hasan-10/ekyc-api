package com.ekyc.api.auth.model;

/**
 * Whether a staff address is still free.
 *
 * <p><strong>ONLY A BOOLEAN GOES OUT, AND THAT IS THE POINT.</strong> The form needs to
 * know one thing — may this address be used — and the answer to that one thing is a
 * boolean. Everything else about an address that is taken (which bank holds it, which role
 * the holder holds, when it was created) is a fact about somebody else's staff, and this
 * endpoint has no business telling an administrator at one bank about the administrator at
 * another.
 *
 * <p>So the refusal that the invitation endpoint gives — "This email is already in use.
 * Use a different email." — is the same information, in the same words, with the same
 * effect on the form. This endpoint exists so the form can ask BEFORE the person submits,
 * not so it can learn more.
 *
 * @param available true when the address is free
 */
public record EmailAvailability(boolean available) {
}
