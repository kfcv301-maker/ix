FROM nginx:stable-alpine
COPY nginx.conf /etc/nginx/nginx.conf
COPY dist.tar.gz /tmp/ix-web.tar.gz
RUN echo "78d04db7ad5e680109ef94de13fde7825d490183fe2c08ddca1651b8c2144cfc  /tmp/ix-web.tar.gz" | sha256sum -c - && tar xzf /tmp/ix-web.tar.gz -C /usr/share/nginx/html && rm /tmp/ix-web.tar.gz
EXPOSE 80
CMD ["nginx","-g","daemon off;"]
