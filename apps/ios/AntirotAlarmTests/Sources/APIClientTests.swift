import XCTest
@testable import Antirot

final class APIClientTests: XCTestCase {
    func testEndpointURLJoinsLeadingSlashPath() throws {
        let url = try APIClient.endpointURL(
            baseURL: URL(string: "https://api.antirot.org")!,
            path: "/v1/auth/google"
        )

        XCTAssertEqual(url.absoluteString, "https://api.antirot.org/v1/auth/google")
    }

    func testEndpointURLJoinsBasePathAndRoute() throws {
        let url = try APIClient.endpointURL(
            baseURL: URL(string: "https://api.antirot.org/api")!,
            path: "/v1/health"
        )

        XCTAssertEqual(url.absoluteString, "https://api.antirot.org/api/v1/health")
    }

    func testDecoderAcceptsBackendTimestampsWithAndWithoutFractionalSeconds() throws {
        let json = Data(#"["2026-07-05T08:00:00Z", "2026-07-05T08:00:00.123456Z"]"#.utf8)
        let dates = try JSONDecoder.antirot.decode([Date].self, from: json)

        XCTAssertEqual(dates[1].timeIntervalSince(dates[0]), 0.123456, accuracy: 0.000001)
    }

    func testTransportErrorIncludesActionableDetails() {
        let error = APIClient.APIError.transportFailed(
            url: "https://api.antirot.org/v1/auth/google",
            underlying: "Could not connect to the server. | NSURLErrorDomain -1004 | URLError -1004"
        )

        XCTAssertEqual(error.shortMessage, "Backend network check failed")
        XCTAssertTrue(error.localizedDescription.contains("before an HTTP response"))
        XCTAssertTrue(error.localizedDescription.contains("NSURLErrorDomain -1004"))
        XCTAssertTrue(error.recoverySuggestion?.contains("/v1/health") == true)
    }

    func testTransportTimeoutExplainsBackendWait() {
        let description = APIClient.transportFailureDescription(URLError(.timedOut))
        XCTAssertTrue(description.contains("timed out before the backend replied"))
        XCTAssertTrue(description.contains("URLError -1001"))

        let error = APIClient.APIError.transportFailed(
            url: "https://api.antirot.org/v1/chat",
            underlying: description
        )

        XCTAssertTrue(error.localizedDescription.contains("timed out before the backend replied"))
        XCTAssertTrue(error.localizedDescription.contains("/v1/chat"))
        XCTAssertTrue(error.localizedDescription.contains("URLError -1001"))
    }
}
