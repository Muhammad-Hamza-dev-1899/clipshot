FROM node:22-alpine
WORKDIR /app
COPY package.json core.mjs server.mjs ./
RUN npm install --omit=dev
USER node
EXPOSE 8080
CMD ["node", "server.mjs"]
