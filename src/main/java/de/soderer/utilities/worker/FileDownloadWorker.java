package de.soderer.utilities.worker;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.net.URLConnection;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

import de.soderer.utilities.UserError;
import de.soderer.utilities.Utilities;

/**
 * Worker that downloads a URL into a new file.
 * Its result is true on success and false if it was cancelled. An HTTP 401 response results in a
 * {@link UserError} with reason {@link UserError.Reason#UnauthenticatedOrUnauthorized}.
 * <p>
 * With credentials (see {@link #withPostCredentials(String, char[])}) the download is requested by POST with
 * "username" and "password" form url encoded in the request body, so they never appear in the URL.
 * The credentials are only sent to the origin (scheme, host and port) of the download URL.
 * </p>
 */
public class FileDownloadWorker extends WorkerSimple<Boolean> {
	/**
	 * Return value of InputStream read methods at the end of the stream.
	 */
	public static final int EOF = -1;

	/**
	 * Maximum number of HTTP redirects followed.
	 */
	private static final int MAX_REDIRECTS = 5;

	private final String downloadUrl;
	private final File destinationFile;
	private Proxy proxy = null;
	private String postUsername = null;
	private char[] postPassword = null;

	/**
	 * Creates a download worker.
	 *
	 * @param parent parent receiving the progress signals, may be null
	 * @param downloadUrl URL to download
	 * @param destinationFile file to create, must not exist yet
	 */
	public FileDownloadWorker(final WorkerParentSimple parent, final String downloadUrl, final File destinationFile) {
		super(parent);

		this.destinationFile = destinationFile;
		this.downloadUrl = downloadUrl;
	}

	/**
	 * Sets the proxy for the download.
	 *
	 * @param proxy proxy configuration, or null for a direct connection
	 */
	public void setProxy(final Proxy proxy) {
		this.proxy = proxy;
	}

	/**
	 * Sets the proxy for the download.
	 *
	 * @param newProxy proxy configuration, or null for a direct connection
	 * @return this worker for chaining
	 */
	public FileDownloadWorker withProxy(final Proxy newProxy) {
		setProxy(newProxy);
		return this;
	}

	/**
	 * Sets credentials, which are sent in the body of a POST request instead of a plain GET request.
	 * The password array is not copied, it must not be cleared before the download is done.
	 *
	 * @param username username, or null for a plain GET request without credentials
	 * @param password password, may be null
	 */
	public void setPostCredentials(final String username, final char[] password) {
		postUsername = username;
		postPassword = password;
	}

	/**
	 * Sets credentials, which are sent in the body of a POST request instead of a plain GET request.
	 * The password array is not copied, it must not be cleared before the download is done.
	 *
	 * @param username username, or null for a plain GET request without credentials
	 * @param password password, may be null
	 * @return this worker for chaining
	 */
	public FileDownloadWorker withPostCredentials(final String username, final char[] password) {
		setPostCredentials(username, password);
		return this;
	}

	@Override
	public Boolean work() throws Exception {
		signalProgress();

		if (destinationFile.exists()) {
			throw new Exception("File already exists: " + destinationFile.getAbsolutePath());
		}

		signalUnlimitedProgress();
		final URLConnection urlConnection;
		try {
			urlConnection = openCheckedConnection();
		} catch (final UserError e) {
			throw e;
		} catch (final Exception e) {
			throw new Exception("Cannot download file: " + e.getMessage(), e);
		}
		itemsToDo = urlConnection.getContentLengthLong();
		// The announced size of the transferred data, which must be received completely
		final long contentLength = itemsToDo;
		if (itemsToDo < 0) {
			itemsToDo = urlConnection.getHeaderFieldLong("Original-Content-Length", 0);
		}
		signalProgress(true);
		try (BufferedInputStream bufferedInputStream = new BufferedInputStream(urlConnection.getInputStream());
				FileOutputStream fileOutputStream = new FileOutputStream(destinationFile)) {
			final byte[] buffer = new byte[4096];
			int readLength;
			while ((readLength = bufferedInputStream.read(buffer)) != EOF) {
				if (cancel) {
					break;
				} else {
					fileOutputStream.write(buffer, 0, readLength);
					itemsDone += readLength;
					signalProgress();
				}
			}
			Utilities.clear(buffer);
		} catch (final Exception e) {
			// The destination did not exist before, so a partially written file can be removed
			destinationFile.delete();
			if (e.getMessage() != null && e.getMessage().toLowerCase(Locale.ROOT).contains("server returned http response code: 401")) {
				throw new UserError("error.userNotAuthenticatedOrNotAuthorized", UserError.Reason.UnauthenticatedOrUnauthorized);
			} else {
				throw new Exception("Cannot download file: " + e.getMessage(), e);
			}
		}

		if (cancel) {
			destinationFile.delete();
			return false;
		} else if (contentLength >= 0 && itemsDone != contentLength) {
			// A connection closed early by the server or a proxy may end the data without an error
			destinationFile.delete();
			throw new Exception("Cannot download file: Download incomplete, received " + itemsDone + " of " + contentLength + " bytes");
		} else {
			signalProgress(true);
			return true;
		}
	}

	/**
	 * Opens the connection to the download URL. For HTTP the response code is checked and redirects are followed,
	 * also from http to https (which HttpURLConnection does not do itself), but not from https to http.
	 * Without this check the body of an error or redirect response would be stored as downloaded file.
	 *
	 * @return connection with a successful response
	 * @throws Exception if the server responds with an error, too many redirects or an insecure redirect
	 */
	private URLConnection openCheckedConnection() throws Exception {
		String currentUrl = downloadUrl;
		// Credentials are only sent with the first request and with redirects keeping the method (307, 308) to the same origin
		boolean sendCredentials = postUsername != null;
		for (int redirectCount = 0;; redirectCount++) {
			final URLConnection urlConnection;
			if (proxy != null) {
				urlConnection = URI.create(currentUrl).toURL().openConnection(proxy);
			} else {
				urlConnection = URI.create(currentUrl).toURL().openConnection();
			}
			urlConnection.setConnectTimeout(30_000);
			urlConnection.setReadTimeout(30_000);
			if (!(urlConnection instanceof HttpURLConnection)) {
				return urlConnection;
			}

			final HttpURLConnection httpConnection = (HttpURLConnection) urlConnection;
			httpConnection.setInstanceFollowRedirects(false);
			if (sendCredentials) {
				sendPostCredentials(httpConnection);
			}
			final int responseCode = httpConnection.getResponseCode();
			if (responseCode == 301 || responseCode == 302 || responseCode == 303 || responseCode == 307 || responseCode == 308) {
				final String location = httpConnection.getHeaderField("Location");
				httpConnection.disconnect();
				if (location == null) {
					throw new Exception("HTTP redirect " + responseCode + " without location");
				} else if (redirectCount >= MAX_REDIRECTS) {
					throw new Exception("Too many HTTP redirects");
				}
				final String nextUrl = URI.create(currentUrl).resolve(location).toString();
				if (currentUrl.toLowerCase(Locale.ROOT).startsWith("https:") && !nextUrl.toLowerCase(Locale.ROOT).startsWith("https:")) {
					throw new Exception("Insecure HTTP redirect from https to: " + nextUrl);
				}
				if (sendCredentials) {
					if (responseCode == 307 || responseCode == 308) {
						// The method and body must be repeated, but credentials must not be sent to another server
						if (!isSameOrigin(currentUrl, nextUrl)) {
							throw new Exception("HTTP redirect of a request with credentials to another server: " + nextUrl);
						}
					} else {
						// 301, 302, 303: the redirect target is requested by GET without credentials
						sendCredentials = false;
					}
				}
				currentUrl = nextUrl;
			} else if (responseCode == 401) {
				httpConnection.disconnect();
				throw new UserError("error.userNotAuthenticatedOrNotAuthorized", UserError.Reason.UnauthenticatedOrUnauthorized);
			} else if (responseCode < 200 || responseCode >= 300) {
				httpConnection.disconnect();
				throw new Exception("Server returned HTTP response code: " + responseCode);
			} else {
				return httpConnection;
			}
		}
	}

	/**
	 * Sends the credentials form url encoded in the body of a POST request.
	 * The password is never converted to a String, the request body is cleared after sending.
	 */
	private void sendPostCredentials(final HttpURLConnection httpConnection) throws Exception {
		final byte[] usernamePart = ("username=" + URLEncoder.encode(postUsername, StandardCharsets.UTF_8) + "&password=").getBytes(StandardCharsets.UTF_8);
		final byte[] passwordPart = formUrlEncode(postPassword == null ? new char[0] : postPassword);
		final byte[] body = new byte[usernamePart.length + passwordPart.length];
		try {
			System.arraycopy(usernamePart, 0, body, 0, usernamePart.length);
			System.arraycopy(passwordPart, 0, body, usernamePart.length, passwordPart.length);

			httpConnection.setRequestMethod("POST");
			httpConnection.setDoOutput(true);
			httpConnection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
			httpConnection.setFixedLengthStreamingMode(body.length);
			try (OutputStream outputStream = httpConnection.getOutputStream()) {
				outputStream.write(body);
			}
		} finally {
			Utilities.clear(passwordPart);
			Utilities.clear(body);
		}
	}

	/**
	 * Form url encoding (application/x-www-form-urlencoded, UTF-8) of a char array without creating a String
	 */
	private static byte[] formUrlEncode(final char[] value) {
		final ByteBuffer utf8Buffer = StandardCharsets.UTF_8.encode(CharBuffer.wrap(value));
		final byte[] utf8Bytes = new byte[utf8Buffer.remaining()];
		utf8Buffer.get(utf8Bytes);
		if (utf8Buffer.hasArray()) {
			Utilities.clear(utf8Buffer.array());
		}

		final byte[] encoded = new byte[utf8Bytes.length * 3];
		int length = 0;
		for (final byte utf8Byte : utf8Bytes) {
			final int unsignedByte = utf8Byte & 0xFF;
			if ((unsignedByte >= 'a' && unsignedByte <= 'z') || (unsignedByte >= 'A' && unsignedByte <= 'Z') || (unsignedByte >= '0' && unsignedByte <= '9')
					|| unsignedByte == '-' || unsignedByte == '_' || unsignedByte == '.' || unsignedByte == '*') {
				encoded[length++] = (byte) unsignedByte;
			} else if (unsignedByte == ' ') {
				encoded[length++] = '+';
			} else {
				encoded[length++] = '%';
				encoded[length++] = (byte) Character.toUpperCase(Character.forDigit(unsignedByte >> 4, 16));
				encoded[length++] = (byte) Character.toUpperCase(Character.forDigit(unsignedByte & 0xF, 16));
			}
		}
		final byte[] result = new byte[length];
		System.arraycopy(encoded, 0, result, 0, length);
		Utilities.clear(utf8Bytes);
		Utilities.clear(encoded);
		return result;
	}

	/**
	 * Checks whether two URLs have the same scheme, host and port
	 */
	private static boolean isSameOrigin(final String url1, final String url2) {
		final URI uri1 = URI.create(url1);
		final URI uri2 = URI.create(url2);
		return uri1.getScheme() != null && uri1.getScheme().equalsIgnoreCase(uri2.getScheme())
				&& uri1.getHost() != null && uri1.getHost().equalsIgnoreCase(uri2.getHost())
				&& getPort(uri1) == getPort(uri2);
	}

	private static int getPort(final URI uri) {
		if (uri.getPort() >= 0) {
			return uri.getPort();
		} else if ("https".equalsIgnoreCase(uri.getScheme())) {
			return 443;
		} else if ("http".equalsIgnoreCase(uri.getScheme())) {
			return 80;
		} else {
			return -1;
		}
	}
}
