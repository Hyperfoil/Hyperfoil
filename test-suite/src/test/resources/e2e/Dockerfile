FROM registry.access.redhat.com/ubi9/openjdk-21:1.23
USER root
RUN microdnf install -y openssh-server openssh-clients zsh shadow-utils \
    && curl -fsSL https://dl.fedoraproject.org/pub/epel/epel-release-latest-9.noarch.rpm -o /tmp/epel-release.rpm \
    && rpm -ivh /tmp/epel-release.rpm \
    && microdnf install -y dash fish \
    && microdnf clean all \
    && rm -f /tmp/epel-release.rpm \
    && ssh-keygen -A \
    && mkdir -p /root/.ssh /var/run/sshd \
    && chmod 700 /root/.ssh \
    && ssh-keygen -q -t rsa -b 2048 -f /root/.ssh/id_rsa -N '' -C hyperfoil-e2e \
    && cp /root/.ssh/id_rsa.pub /root/.ssh/authorized_keys \
    && chmod 600 /root/.ssh/id_rsa /root/.ssh/authorized_keys \
    && sed -i 's/^#\?PermitRootLogin.*/PermitRootLogin prohibit-password/' /etc/ssh/sshd_config \
    && sed -i 's/^#\?PasswordAuthentication.*/PasswordAuthentication no/' /etc/ssh/sshd_config \
    && printf '\nPermitRootLogin prohibit-password\nPasswordAuthentication no\n' >> /etc/ssh/sshd_config
EXPOSE 22
CMD ["/usr/sbin/sshd", "-D", "-e"]