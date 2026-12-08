# draw.io with S3 storage
#
# The image serves the draw.io editor and adds two features to the save and
# open dialogs: "Save to S3" and "Open from S3". All S3 settings are passed
# to the container as environment variables, they are read by S3Servlet
# (src/main/server/java/com/mxgraph/online/S3Servlet.java), so the access key
# and secret key are never sent to the browser.
#
# Example:
#
#   docker build -t drawio-s3 .
#   docker run -p 8080:8080 \
#     -e S3_BUCKET=diagrams \
#     -e S3_REGION=us-east-1 \
#     -e S3_ACCESS_KEY=... \
#     -e S3_SECRET_KEY=... \
#     drawio-s3
#
# Supported environment variables:
#
#   S3_BUCKET        bucket name (required, S3 is disabled without it)
#   S3_ACCESS_KEY    access key id (required, AWS_ACCESS_KEY_ID is a fallback)
#   S3_SECRET_KEY    secret access key (required, AWS_SECRET_ACCESS_KEY is a fallback)
#   S3_REGION        region, default us-east-1
#   S3_ENDPOINT      custom endpoint for MinIO and other S3 clones, eg. http://minio:9000
#   S3_SESSION_TOKEN optional session token
#   S3_PREFIX        key prefix of all files, eg. diagrams/
#   S3_PATH_STYLE    true for path style requests, default true for custom endpoints
#   S3_TITLE         label of the storage in the dialogs, default S3
#   S3_READONLY      true to disable saving and deleting, default false
#   S3_MAX_SIZE      maximum upload size in bytes, default 52428800 (50MB)

FROM tomcat:9.0-jdk11-temurin

ENV CATALINA_OPTS="-Xms128m -Xmx1024m" \
	S3_BUCKET="" \
	S3_ACCESS_KEY="" \
	S3_SECRET_KEY="" \
	S3_REGION="us-east-1" \
	S3_ENDPOINT="" \
	S3_SESSION_TOKEN="" \
	S3_PREFIX="" \
	S3_PATH_STYLE="" \
	S3_TITLE="S3" \
	S3_READONLY="false" \
	S3_MAX_SIZE="52428800"

# Removes the default webapps of tomcat
RUN set -eux; \
	rm -rf /usr/local/tomcat/webapps/*; \
	mkdir -p /usr/local/tomcat/webapps/draw

COPY src/main/webapp /usr/local/tomcat/webapps/draw

# Compiles the servlets of the webapp, eg. S3Servlet
COPY src/main/server/java /tmp/src
RUN set -eux; \
	mkdir -p /usr/local/tomcat/webapps/draw/WEB-INF/classes; \
	find /tmp/src -name '*.java' > /tmp/sources.txt; \
	javac -encoding UTF-8 -source 8 -target 8 \
		-cp "/usr/local/tomcat/webapps/draw/WEB-INF/lib/*" \
		-d /usr/local/tomcat/webapps/draw/WEB-INF/classes \
		@/tmp/sources.txt; \
	rm -rf /tmp/src /tmp/sources.txt

EXPOSE 8080

CMD ["catalina.sh", "run"]
