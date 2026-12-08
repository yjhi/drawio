/**
 * Copyright (c) 2026, draw.io AG
 *
 * S3 storage proxy for the draw.io editor. The credentials never leave the
 * server, the browser only talks to the endpoints of this servlet. All
 * configuration is read from environment variables so that the settings can
 * be passed to the docker image:
 *
 *   S3_BUCKET          (required) bucket name
 *   S3_ACCESS_KEY      (required) access key id (AWS_ACCESS_KEY_ID is a fallback)
 *   S3_SECRET_KEY      (required) secret access key (AWS_SECRET_ACCESS_KEY is a fallback)
 *   S3_REGION          region, default us-east-1
 *   S3_ENDPOINT        custom endpoint, eg. http://minio:9000, default AWS S3
 *   S3_SESSION_TOKEN   optional session token
 *   S3_PREFIX          optional key prefix for all files
 *   S3_PATH_STYLE      true to use path style requests, default true for custom endpoints
 *   S3_TITLE           label of the storage in the UI, default S3
 *   S3_READONLY        true to reject uploads and deletes, default false
 *   S3_MAX_SIZE        maximum upload size in bytes, default 52428800 (50MB)
 *
 * Endpoints (all relative to the webapp):
 *
 *   GET    /s3/config.js    JavaScipt with the public configuration
 *   GET    /s3/list         JSON with the objects of the bucket
 *   GET    /s3/file?key=    content of the given object
 *   PUT    /s3/file?key=    writes the request body as the given object
 *   DELETE /s3/file?key=    deletes the given object
 *
 * All objects are stored below a scope folder which is taken from the
 * Authorization header of the request: with HTTP Basic authentication the
 * scope is users/<user name>, without the header the public scope is used.
 */
package com.mxgraph.online;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.TreeMap;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.xml.parsers.DocumentBuilderFactory;

import org.w3c.dom.Document;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

@SuppressWarnings("serial")
public class S3Servlet extends HttpServlet
{
	private static final String ALGORITHM = "AWS4-HMAC-SHA256";
	private static final String SERVICE = "s3";
	private static final String PUBLIC_SCOPE = "public";
	private static final String USERS_SCOPE = "users";

	private String bucket;
	private String region;
	private String accessKey;
	private String secretKey;
	private String sessionToken;
	private String endpoint;
	private String prefix;
	private String title;
	private boolean pathStyle;
	private boolean enabled;
	private boolean readOnly;
	private int maxSize;

	@Override
	public void init() throws ServletException
	{
		super.init();

		bucket = env("S3_BUCKET", null);
		region = env("S3_REGION", "us-east-1");
		accessKey = env("S3_ACCESS_KEY", env("AWS_ACCESS_KEY_ID", null));
		secretKey = env("S3_SECRET_KEY", env("AWS_SECRET_ACCESS_KEY", null));
		sessionToken = env("S3_SESSION_TOKEN", null);
		prefix = env("S3_PREFIX", "");
		title = env("S3_TITLE", "S3");
		readOnly = "true".equalsIgnoreCase(env("S3_READONLY", "false"));

		try
		{
			maxSize = Integer.parseInt(env("S3_MAX_SIZE", "52428800"));
		}
		catch (NumberFormatException e)
		{
			maxSize = 52428800;
		}

		String custom = env("S3_ENDPOINT", null);
		endpoint = (custom != null && custom.length() > 0) ? custom :
			("https://s3." + ("us-east-1".equals(region) ? "" : region + ".") + "amazonaws.com");

		if (endpoint.indexOf("://") < 0)
		{
			endpoint = "https://" + endpoint;
		}

		String ps = env("S3_PATH_STYLE", null);
		pathStyle = (ps != null) ? "true".equalsIgnoreCase(ps) : (custom != null && custom.length() > 0);

		enabled = bucket != null && bucket.length() > 0 && accessKey != null &&
			accessKey.length() > 0 && secretKey != null && secretKey.length() > 0;

		if (!enabled)
		{
			log("S3 storage is disabled, S3_BUCKET, S3_ACCESS_KEY and S3_SECRET_KEY are required");
		}
	}

	private static String env(String name, String def)
	{
		String value = System.getenv(name);

		return (value != null && value.length() > 0) ? value : def;
	}

	@Override
	protected void doGet(HttpServletRequest req, HttpServletResponse resp)
		throws ServletException, IOException
	{
		String path = req.getPathInfo();

		// The public configuration script is also served when disabled
		if (path != null && path.endsWith("config.js"))
		{
			writeConfig(resp);
			return;
		}

		if (!checkEnabled(resp))
		{
			return;
		}

		if (path != null && path.endsWith("/list"))
		{
			listObjects(req, resp);
		}
		else if (path != null && path.endsWith("/file"))
		{
			getObject(req, resp);
		}
		else
		{
			sendError(resp, 404, "Not found");
		}
	}

	@Override
	protected void doPut(HttpServletRequest req, HttpServletResponse resp)
		throws ServletException, IOException
	{
		if (!checkEnabled(resp))
		{
			return;
		}

		if (readOnly)
		{
			sendError(resp, 403, "The S3 storage is read-only");
			return;
		}

		String key = resolveKey(req, resp);

		if (key == null)
		{
			return;
		}

		if (req.getContentLength() > maxSize)
		{
			sendError(resp, 413, "File too large");
			return;
		}

		byte[] data = readAll(req.getInputStream(), maxSize);
		String contentType = req.getContentType();

		if (contentType == null || contentType.length() == 0)
		{
			contentType = "application/octet-stream";
		}

		try
		{
			S3Response res = execute("PUT", key, data, contentType, null);
			Map<String, String> headers = res.headers;
			String etag = headers.get("etag");

			if (res.status >= 200 && res.status < 300)
			{
				resp.setContentType("application/json");
				resp.setCharacterEncoding("UTF-8");
				write(resp.getOutputStream(), ("{\"etag\": " +
					jsonString((etag != null) ? etag : "") + "}").getBytes(StandardCharsets.UTF_8));
			}
			else
			{
				sendError(resp, res.status, errorMessage(res));
			}
		}
		catch (Exception e)
		{
			sendError(resp, 502, e.getMessage());
		}
	}

	@Override
	protected void doDelete(HttpServletRequest req, HttpServletResponse resp)
		throws ServletException, IOException
	{
		if (!checkEnabled(resp))
		{
			return;
		}

		if (readOnly)
		{
			sendError(resp, 403, "The S3 storage is read-only");
			return;
		}

		String key = resolveKey(req, resp);

		if (key == null)
		{
			return;
		}

		try
		{
			S3Response res = execute("DELETE", key, new byte[0], null, null);

			if (res.status >= 200 && res.status < 300)
			{
				resp.setContentType("application/json");
				resp.setCharacterEncoding("UTF-8");
				write(resp.getOutputStream(), "{\"deleted\": true}".getBytes(StandardCharsets.UTF_8));
			}
			else
			{
				sendError(resp, res.status, errorMessage(res));
			}
		}
		catch (Exception e)
		{
			sendError(resp, 502, e.getMessage());
		}
	}

	/**
	 * Returns the status and ETag of the given object without the body.
	 */
	@Override
	protected void doHead(HttpServletRequest req, HttpServletResponse resp)
		throws ServletException, IOException
	{
		if (!enabled)
		{
			resp.setStatus(503);
			return;
		}

		String key = getKey(req);
		String scope = getScope(req);

		if (key == null || key.length() == 0)
		{
			resp.setStatus(400);
			return;
		}

		if (scope == null)
		{
			resp.setStatus(401);
			return;
		}

		try
		{
			S3Response res = execute("HEAD", toScopedKey(key, scope), new byte[0], null, null);
			resp.setStatus((res.status >= 200 && res.status < 300) ? 200 : res.status);
			String etag = res.headers.get("etag");

			if (etag != null)
			{
				resp.setHeader("ETag", etag);
			}
		}
		catch (Exception e)
		{
			resp.setStatus(502);
		}
	}

	/**
	 * Writes the public part of the configuration as a JavaScript file that is
	 * loaded by the editor before the application starts.
	 */
	private void writeConfig(HttpServletResponse resp) throws IOException
	{
		StringBuilder js = new StringBuilder();
		js.append("window.DRAWIO_S3_CONFIG = {");
		js.append("\"enabled\": ").append(enabled);
		js.append(", \"title\": ").append(jsonString(title));
		js.append(", \"bucket\": ").append(jsonString((bucket != null) ? bucket : ""));
		js.append(", \"prefix\": ").append(jsonString((prefix != null) ? prefix : ""));
		js.append(", \"readOnly\": ").append(readOnly);
		js.append(", \"maxSize\": ").append(maxSize);
		js.append("};\n");

		resp.setContentType("application/javascript");
		resp.setCharacterEncoding("UTF-8");
		resp.setHeader("Cache-Control", "no-store");
		write(resp.getOutputStream(), js.toString().getBytes(StandardCharsets.UTF_8));
	}

	private boolean checkEnabled(HttpServletResponse resp) throws IOException
	{
		if (!enabled)
		{
			sendError(resp, 503, "S3 storage is not configured");
			return false;
		}

		return true;
	}

	private String getKey(HttpServletRequest req)
	{
		String key = req.getParameter("key");

		// Keys are URI-encoded by the client, the container decodes the query
		if (key != null)
		{
			key = key.replace('\\', '/');

			while (key.startsWith("/"))
			{
				key = key.substring(1);
			}
		}

		return key;
	}

	/**
	 * Returns the key for the given request inside the scope of the current
	 * user, or null if the key is missing or the authorization header is
	 * invalid (an error response is sent in this case).
	 */
	private String resolveKey(HttpServletRequest req, HttpServletResponse resp)
		throws IOException
	{
		String key = getKey(req);

		if (key == null || key.length() == 0)
		{
			sendError(resp, 400, "Missing parameter: key");
			return null;
		}

		String scope = getScope(req);

		if (scope == null)
		{
			sendError(resp, 401, "Invalid authorization header");
			return null;
		}

		return toScopedKey(key, scope);
	}

	/**
	 * Returns the scope folder of the request, which is users/<user name> for
	 * requests with an HTTP Basic authorization header and public otherwise.
	 * Returns null if the header is present but not valid.
	 */
	private static String getScope(HttpServletRequest req)
	{
		String header = req.getHeader("Authorization");

		if (header == null || header.trim().length() == 0)
		{
			return PUBLIC_SCOPE;
		}

		String user = getBasicUser(header);

		return (user != null) ? USERS_SCOPE + "/" + user : null;
	}

	/**
	 * Returns the user name of the given HTTP Basic authorization header, or
	 * null if the header is not valid.
	 */
	private static String getBasicUser(String header)
	{
		if (!header.regionMatches(true, 0, "Basic ", 0, 6))
		{
			return null;
		}

		try
		{
			String decoded = new String(Base64.getDecoder().decode(header.substring(6).trim()),
				StandardCharsets.UTF_8);
			int index = decoded.indexOf(':');
			String user = ((index >= 0) ? decoded.substring(0, index) : decoded).trim();

			// The name is used as a folder, so only safe characters are allowed
			if (user.length() == 0 || user.length() > 128)
			{
				return null;
			}

			for (int i = 0; i < user.length(); i++)
			{
				char c = user.charAt(i);

				if (!((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') ||
					(c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.' || c == '@'))
				{
					return null;
				}
			}

			return user;
		}
		catch (IllegalArgumentException e)
		{
			return null;
		}
	}

	/**
	 * Returns the given key inside the given scope. A scope at the start of the
	 * key is removed first, so keys returned by the list endpoint can be passed
	 * to the file endpoints unchanged.
	 */
	private static String toScopedKey(String key, String scope)
	{
		String result = stripScope(key);

		return scope + ((result.length() > 0) ? "/" + result : "");
	}

	private static String stripScope(String key)
	{
		if (key == null)
		{
			return "";
		}

		String result = key.replace('\\', '/');

		while (result.startsWith("/"))
		{
			result = result.substring(1);
		}

		if (result.equals(PUBLIC_SCOPE) || result.startsWith(PUBLIC_SCOPE + "/"))
		{
			result = result.substring(PUBLIC_SCOPE.length());
		}
		else if (result.equals(USERS_SCOPE) || result.startsWith(USERS_SCOPE + "/"))
		{
			result = result.substring(USERS_SCOPE.length());
			int index = result.indexOf('/', 1);
			result = (index >= 0) ? result.substring(index) : "";
		}

		while (result.startsWith("/"))
		{
			result = result.substring(1);
		}

		return result;
	}

	private void listObjects(HttpServletRequest req, HttpServletResponse resp) throws IOException
	{
		String scope = getScope(req);

		if (scope == null)
		{
			sendError(resp, 401, "Invalid authorization header");
			return;
		}

		String listPrefix = (prefix != null) ? prefix : "";

		if (listPrefix.length() > 0 && !listPrefix.endsWith("/"))
		{
			listPrefix += "/";
		}

		String sub = req.getParameter("prefix");

		if (sub != null && sub.length() > 0)
		{
			sub = stripScope(sub);
		}

		listPrefix += (sub != null) ? sub : "";
		listPrefix = toScopedKey(listPrefix, scope);

		// Avoids matching other scopes that start with the same user name
		if (listPrefix.equals(scope))
		{
			listPrefix += "/";
		}

		Map<String, String> query = new TreeMap<String, String>();
		query.put("list-type", "2");
		query.put("max-keys", "1000");
		query.put("prefix", listPrefix);

		try
		{
			S3Response res = execute("GET", "", new byte[0], null, query);

			if (res.status < 200 || res.status >= 300)
			{
				sendError(resp, (res.status != 200) ? res.status : 502, errorMessage(res));
				return;
			}

			List<String[]> files = parseList(res.body, listPrefix);

			StringBuilder json = new StringBuilder();
			json.append("{\"prefix\": ").append(jsonString(listPrefix));
			json.append(", \"files\": [");

			for (int i = 0; i < files.size(); i++)
			{
				String[] file = files.get(i);

				if (i > 0)
				{
					json.append(", ");
				}

				json.append("{\"key\": ").append(jsonString(file[0]));
				json.append(", \"name\": ").append(jsonString(file[1]));
				json.append(", \"size\": ").append(file[2]);
				json.append(", \"modified\": ").append(jsonString(file[3]));
				json.append("}");
			}

			json.append("]}");

			resp.setContentType("application/json");
			resp.setCharacterEncoding("UTF-8");
			resp.setHeader("Cache-Control", "no-store");
			write(resp.getOutputStream(), json.toString().getBytes(StandardCharsets.UTF_8));
		}
		catch (Exception e)
		{
			sendError(resp, 502, e.getMessage());
		}
	}

	private List<String[]> parseList(byte[] body, String listPrefix) throws Exception
	{
		List<String[]> result = new ArrayList<String[]>();

		if (body == null || body.length == 0)
		{
			return result;
		}

		DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
		factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
		Document doc = factory.newDocumentBuilder().parse(new java.io.ByteArrayInputStream(body));
		NodeList contents = doc.getElementsByTagName("Contents");

		for (int i = 0; i < contents.getLength(); i++)
		{
			Node item = contents.item(i);
			String key = null;
			String size = "0";
			String modified = "";

			for (Node child = item.getFirstChild(); child != null; child = child.getNextSibling())
			{
				String name = child.getNodeName();

				if ("Key".equals(name))
				{
					key = child.getTextContent();
				}
				else if ("Size".equals(name))
				{
					size = child.getTextContent();
				}
				else if ("LastModified".equals(name))
				{
					modified = child.getTextContent();
				}
			}

			if (key != null && key.length() > 0 && !key.endsWith("/"))
			{
				String displayName = key.startsWith(listPrefix) ?
					key.substring(listPrefix.length()) : key;
				result.add(new String[] {key, displayName, size, modified});
			}
		}

		return result;
	}

	private void getObject(HttpServletRequest req, HttpServletResponse resp) throws IOException
	{
		String key = resolveKey(req, resp);

		if (key == null)
		{
			return;
		}

		try
		{
			S3Response res = execute("GET", key, new byte[0], null, null);

			if (res.status >= 200 && res.status < 300)
			{
				resp.setStatus(200);
				resp.setContentType(getContentType(key));
				resp.setHeader("Cache-Control", "no-store");
				String etag = res.headers.get("etag");

				if (etag != null)
				{
					resp.setHeader("ETag", etag);
				}

				write(resp.getOutputStream(), res.body);
			}
			else if (res.status == 404)
			{
				sendError(resp, 404, "File not found");
			}
			else
			{
				sendError(resp, res.status, errorMessage(res));
			}
		}
		catch (Exception e)
		{
			sendError(resp, 502, e.getMessage());
		}
	}

	private static String getContentType(String key)
	{
		String lower = key.toLowerCase(Locale.ENGLISH);

		if (lower.endsWith(".png"))
		{
			return "image/png";
		}
		else if (lower.endsWith(".svg"))
		{
			return "image/svg+xml";
		}
		else if (lower.endsWith(".jpg") || lower.endsWith(".jpeg"))
		{
			return "image/jpeg";
		}
		else if (lower.endsWith(".gif"))
		{
			return "image/gif";
		}
		else if (lower.endsWith(".pdf"))
		{
			return "application/pdf";
		}
		else if (lower.endsWith(".html") || lower.endsWith(".htm"))
		{
			return "text/html; charset=UTF-8";
		}
		else if (lower.endsWith(".xml") || lower.endsWith(".drawio"))
		{
			return "application/xml; charset=UTF-8";
		}
		else
		{
			return "application/octet-stream";
		}
	}

	/**
	 * Executes a request against S3 with an AWS Signature Version 4.
	 */
	private S3Response execute(String method, String key, byte[] data,
		String contentType, Map<String, String> queryParams) throws Exception
	{
		URL base = new URL(endpoint);
		String scheme = base.getProtocol();
		int port = (base.getPort() > 0) ? base.getPort() : base.getDefaultPort();
		boolean defaultPort = (port == base.getDefaultPort());
		String host = base.getHost();
		String hostHeader = defaultPort ? host : (host + ":" + port);

		if (!pathStyle)
		{
			hostHeader = bucket + "." + hostHeader;
		}

		String path = "/" + encode((key != null) ? key : "", false);

		if (pathStyle)
		{
			path = "/" + encode(bucket, false) + path;
		}

		String canonicalQuery = (queryParams != null) ? canonicalQuery(queryParams) : "";
		String url = scheme + "://" + hostHeader + path +
			((canonicalQuery.length() > 0) ? "?" + canonicalQuery : "");

		String amzDate = amzDate();
		String dateStamp = amzDate.substring(0, 8);
		String payloadHash = sha256Hex(data);

		StringBuilder canonicalHeaders = new StringBuilder();
		canonicalHeaders.append("host:").append(hostHeader).append("\n");
		canonicalHeaders.append("x-amz-content-sha256:").append(payloadHash).append("\n");
		canonicalHeaders.append("x-amz-date:").append(amzDate).append("\n");

		String signedHeaders = "host;x-amz-content-sha256;x-amz-date";

		if (sessionToken != null && sessionToken.length() > 0)
		{
			canonicalHeaders.append("x-amz-security-token:").append(sessionToken).append("\n");
			signedHeaders += ";x-amz-security-token";
		}

		String canonicalRequest = method + "\n" + path + "\n" + canonicalQuery + "\n" +
			canonicalHeaders.toString() + "\n" + signedHeaders + "\n" + payloadHash;

		String scope = dateStamp + "/" + region + "/" + SERVICE + "/aws4_request";
		String stringToSign = ALGORITHM + "\n" + amzDate + "\n" + scope + "\n" +
			sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));

		byte[] signingKey = getSignatureKey(secretKey, dateStamp, region, SERVICE);
		String signature = hex(hmac(signingKey, stringToSign));

		String authorization = ALGORITHM + " Credential=" + accessKey + "/" + scope +
			", SignedHeaders=" + signedHeaders + ", Signature=" + signature;

		HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
		conn.setRequestMethod(method);
		conn.setConnectTimeout(30000);
		conn.setReadTimeout(60000);
		conn.setRequestProperty("x-amz-content-sha256", payloadHash);
		conn.setRequestProperty("x-amz-date", amzDate);
		conn.setRequestProperty("Authorization", authorization);

		if (sessionToken != null && sessionToken.length() > 0)
		{
			conn.setRequestProperty("x-amz-security-token", sessionToken);
		}

		if (contentType != null)
		{
			conn.setRequestProperty("Content-Type", contentType);
		}

		if (data != null && data.length > 0 || "PUT".equals(method))
		{
			conn.setDoOutput(true);
			conn.setFixedLengthStreamingMode(data.length);
			OutputStream os = conn.getOutputStream();
			os.write(data);
			os.close();
		}

		S3Response response = new S3Response();
		response.status = conn.getResponseCode();
		response.headers.put("etag", conn.getHeaderField("ETag"));
		InputStream is = (response.status >= 400) ? conn.getErrorStream() : conn.getInputStream();
		response.body = readAll(is, 16 * 1024 * 1024);

		return response;
	}

	private String errorMessage(S3Response res)
	{
		String text = (res.body != null) ? new String(res.body, StandardCharsets.UTF_8) : "";
		String message = null;

		try
		{
			DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
			factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
			Document doc = factory.newDocumentBuilder().parse(
				new java.io.ByteArrayInputStream(res.body));
			NodeList codes = doc.getElementsByTagName("Code");
			NodeList messages = doc.getElementsByTagName("Message");
			String code = (codes.getLength() > 0) ? codes.item(0).getTextContent() : null;
			String msg = (messages.getLength() > 0) ? messages.item(0).getTextContent() : null;
			message = ((code != null) ? code : "") + ((msg != null) ? (": " + msg) : "");
		}
		catch (Exception e)
		{
			message = (text.length() > 0) ? text : ("S3 request failed with status " + res.status);
		}

		return (message.length() > 0) ? message : ("S3 request failed with status " + res.status);
	}

	private static String canonicalQuery(Map<String, String> params)
	{
		// TreeMap keeps the parameters sorted by name as required
		StringBuilder result = new StringBuilder();

		for (Map.Entry<String, String> entry : params.entrySet())
		{
			if (result.length() > 0)
			{
				result.append("&");
			}

			result.append(encode(entry.getKey(), true));
			result.append("=");
			result.append(encode(entry.getValue(), true));
		}

		return result.toString();
	}

	private static String amzDate()
	{
		SimpleDateFormat format = new SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.ENGLISH);
		format.setTimeZone(TimeZone.getTimeZone("UTC"));

		return format.format(new Date());
	}

	private static byte[] getSignatureKey(String key, String date, String region, String service)
		throws Exception
	{
		byte[] kDate = hmac(("AWS4" + key).getBytes(StandardCharsets.UTF_8), date);
		byte[] kRegion = hmac(kDate, region);
		byte[] kService = hmac(kRegion, service);

		return hmac(kService, "aws4_request");
	}

	private static byte[] hmac(byte[] key, String data) throws Exception
	{
		Mac mac = Mac.getInstance("HmacSHA256");
		mac.init(new SecretKeySpec(key, "HmacSHA256"));

		return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
	}

	private static String sha256Hex(byte[] data)
	{
		try
		{
			MessageDigest digest = MessageDigest.getInstance("SHA-256");

			return hex(digest.digest(data));
		}
		catch (Exception e)
		{
			throw new RuntimeException(e);
		}
	}

	private static String hex(byte[] data)
	{
		StringBuilder result = new StringBuilder();

		for (int i = 0; i < data.length; i++)
		{
			result.append(String.format("%02x", data[i] & 0xff));
		}

		return result.toString();
	}

	/**
	 * URI-encodes the given string as required by AWS Signature Version 4.
	 */
	private static String encode(String value, boolean encodeSlash)
	{
		StringBuilder result = new StringBuilder();

		try
		{
			byte[] bytes = value.getBytes("UTF-8");

			for (int i = 0; i < bytes.length; i++)
			{
				int b = bytes[i] & 0xff;
				char c = (char) b;

				if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') ||
					(c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.' ||
					c == '~' || (c == '/' && !encodeSlash))
				{
					result.append(c);
				}
				else
				{
					result.append('%');
					result.append(Character.toUpperCase(Character.forDigit((b >> 4) & 0xf, 16)));
					result.append(Character.toUpperCase(Character.forDigit(b & 0xf, 16)));
				}
			}
		}
		catch (Exception e)
		{
			throw new RuntimeException(e);
		}

		return result.toString();
	}

	private static byte[] readAll(InputStream is, int limit) throws IOException
	{
		if (is == null)
		{
			return new byte[0];
		}

		ByteArrayOutputStream output = new ByteArrayOutputStream();
		byte[] buffer = new byte[8192];
		int read = 0;
		int total = 0;

		while ((read = is.read(buffer)) != -1)
		{
			total += read;

			if (total > limit)
			{
				throw new IOException("File too large");
			}

			output.write(buffer, 0, read);
		}

		is.close();

		return output.toByteArray();
	}

	private static void write(OutputStream os, byte[] data) throws IOException
	{
		os.write(data);
		os.flush();
	}

	private static void sendError(HttpServletResponse resp, int status, String message)
		throws IOException
	{
		resp.setStatus(status);
		resp.setContentType("application/json");
		resp.setCharacterEncoding("UTF-8");
		write(resp.getOutputStream(), ("{\"error\": " + jsonString(message) + "}").getBytes(StandardCharsets.UTF_8));
	}

	private static String jsonString(String value)
	{
		if (value == null)
		{
			return "null";
		}

		StringBuilder result = new StringBuilder();
		result.append('"');

		for (int i = 0; i < value.length(); i++)
		{
			char c = value.charAt(i);

			switch (c)
			{
				case '"': result.append("\\\""); break;
				case '\\': result.append("\\\\"); break;
				case '\n': result.append("\\n"); break;
				case '\r': result.append("\\r"); break;
				case '\t': result.append("\\t"); break;
				default:
					if (c < 0x20)
					{
						result.append(String.format("\\u%04x", (int) c));
					}
					else
					{
						result.append(c);
					}
			}
		}

		result.append('"');

		return result.toString();
	}

	/**
	 * Result of a request to S3.
	 */
	private static class S3Response
	{
		int status;
		byte[] body;
		Map<String, String> headers = new TreeMap<String, String>();
	}
}
