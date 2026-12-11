FROM nginx:stable-alpine
COPY nginx.conf /etc/nginx/nginx.conf
COPY dist.tar.gz /tmp/ix-web.tar.gz
RUN echo "7dd9329faea21104cd8f6c74a47b7a41d85b45c94130c1bddeaf9c9376a76e15  /tmp/ix-web.tar.gz" | sha256sum -c - && tar xzf /tmp/ix-web.tar.gz -C /usr/share/nginx/html && rm /tmp/ix-web.tar.gz
EXPOSE 80
CMD ["nginx","-g","daemon off;"]
