FROM nginx:stable-alpine
COPY nginx.conf /etc/nginx/nginx.conf
COPY dist.tar.gz /tmp/ix-web.tar.gz
RUN echo "5d4bec51d75489958cb3d84458e2b8e6207ec0173ab49934d3bb74d3e886e50b  /tmp/ix-web.tar.gz" | sha256sum -c - && tar xzf /tmp/ix-web.tar.gz -C /usr/share/nginx/html && rm /tmp/ix-web.tar.gz
EXPOSE 80
CMD ["nginx","-g","daemon off;"]
