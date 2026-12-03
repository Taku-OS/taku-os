// Deterministic signer for transport and store fixtures. Native and bridge tests cover the wire signature.
export const fixtureAuth = {
  peerChallenge: () => ['device', 'nonce', 'paired-proof'],
  requestAuthorization: (_token, method, path) => 'Taku1 fixture ' + method + ' ' + path,
};
